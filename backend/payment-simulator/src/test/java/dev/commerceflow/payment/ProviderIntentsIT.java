package dev.commerceflow.payment;
import java.util.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import com.fasterxml.jackson.databind.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.*;
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT) @ActiveProfiles("provider") @Testcontainers
class ProviderIntentsIT {
 static String secret(){byte[] v=new byte[32];new java.security.SecureRandom().nextBytes(v);return HexFormat.of().formatHex(v);}
 static String image(){var p=new Properties();try(var in=Files.newInputStream(Path.of(System.getProperty("commerceflow.root"),"deploy/versions.env"))){p.load(in);}catch(Exception e){throw new IllegalStateException(e);}String image=p.getProperty("MYSQL_IMAGE");if(image==null||!image.matches("mysql:.+@sha256:[a-f0-9]{64}"))throw new IllegalStateException("Pinned official MySQL image required");return image;}
 static final String APP=secret(),MIGRATOR=secret();static final byte[] KEY=new byte[64];static{new java.security.SecureRandom().nextBytes(KEY);}
 @Container static final MySQLContainer<?> MYSQL=new MySQLContainer<>(org.testcontainers.utility.DockerImageName.parse(image()).asCompatibleSubstituteFor("mysql")).withDatabaseName("commerceflow_provider").withUsername("bootstrap").withPassword(secret())
  .withEnv("PROVIDER_APP_PASSWORD",APP).withEnv("PROVIDER_MIGRATION_PASSWORD",MIGRATOR)
  .withCopyFileToContainer(org.testcontainers.utility.MountableFile.forHostPath(Path.of(System.getProperty("commerceflow.root"),"deploy/provider/10-provider-users.sh").toString(),0755),"/docker-entrypoint-initdb.d/10-provider-users.sh");
 @DynamicPropertySource static void props(DynamicPropertyRegistry p)throws Exception{
  if(!MYSQL.isRunning())MYSQL.start();try(var c=DriverManager.getConnection(MYSQL.getJdbcUrl(),"root",MYSQL.getPassword());var s=c.createStatement()){
   s.execute("CREATE DATABASE IF NOT EXISTS commerceflow_trade");s.execute("CREATE TABLE IF NOT EXISTS commerceflow_trade.sentinel(id INT PRIMARY KEY)");
  }
  Flyway.configure().dataSource(MYSQL.getJdbcUrl(),"provider_migrator",MIGRATOR).locations("classpath:db/provider").cleanDisabled(true).load().migrate();
  p.add("provider.database.url",MYSQL::getJdbcUrl);p.add("provider.database.username",()->"provider_app");p.add("provider.database.password",()->APP);p.add("provider.signing-key-base64",()->Base64.getEncoder().encodeToString(KEY));
 }
 @Autowired TestRestTemplate http;@Autowired ObjectMapper json;@Autowired JdbcTemplate jdbc;@Autowired ProviderSignatures signatures;
 String id(){return "pay_"+UUID.randomUUID().toString().replace("-","");}
 String order(){return Long.toString(java.util.concurrent.ThreadLocalRandom.current().nextLong(1,Long.MAX_VALUE));}
 String path(String id){return "/api/provider/intents/"+id;}
 String body(String order,String amount)throws Exception{return json.writeValueAsString(Map.of("orderId",order,"amountCents",amount,"currency","CNY"));}
 HttpHeaders signed(HttpMethod method,String path,String body,long timestamp,String nonce){var h=new HttpHeaders();h.setContentType(MediaType.APPLICATION_JSON);h.set("X-Provider-Timestamp",Long.toString(timestamp));h.set("X-Provider-Nonce",nonce);h.set("X-Provider-Signature",signatures.request(method.name(),path,timestamp,nonce,body.getBytes(StandardCharsets.UTF_8)));return h;}
 ResponseEntity<String> call(HttpMethod method,String path,String body){return http.exchange(path,method,new HttpEntity<>(body,signed(method,path,body,Instant.now().getEpochSecond(),UUID.randomUUID().toString())),String.class);}
 JsonNode expect(ResponseEntity<String> response,int status)throws Exception{assertThat(response.getStatusCode().value()).isEqualTo(status);return json.readTree(response.getBody());}
 @AfterEach void reconcile(){assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_intent i LEFT JOIN provider_payment p ON p.intent_id=i.id WHERE (i.state='PAID' AND p.intent_id IS NULL) OR (i.state<>'PAID' AND p.intent_id IS NOT NULL)",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_payment p JOIN provider_intent i ON i.id=p.intent_id WHERE NOT(JSON_UNQUOTE(JSON_EXTRACT(p.event_payload,'$.intentId'))<=>i.id) OR NOT(JSON_UNQUOTE(JSON_EXTRACT(p.event_payload,'$.paymentId'))<=>p.payment_id) OR NOT(JSON_UNQUOTE(JSON_EXTRACT(p.event_payload,'$.amountCents'))<=>CAST(i.amount_cents AS CHAR))",Long.class)).isZero();}
 @Test void createReplaysBindOrderAndMoneyAndPreventSecondId()throws Exception{String id=id(),order=order(),body=body(order,"9007199254740993");var first=expect(call(HttpMethod.PUT,path(id),body),201);assertThat(expect(call(HttpMethod.PUT,path(id),body),200)).isEqualTo(first);expect(call(HttpMethod.PUT,path(id),body(order,"1")),409);expect(call(HttpMethod.PUT,path(id()),body),409);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_intent WHERE order_id=?",Long.class,order)).isOne();expect(call(HttpMethod.PUT,path(id()),"{\"orderId\":\"1\",\"amountCents\":1,\"currency\":\"CNY\"}"),400);expect(call(HttpMethod.PUT,path(id()),body(order(),"9223372036854775808")),400);}
 @Test void closeBeforeCreateIsDurableTombstoneAndRejectsLaterPay()throws Exception{String id=id();var closed=expect(call(HttpMethod.POST,path(id)+"/close",""),200);assertThat(closed.path("state").asText()).isEqualTo("CLOSED");var late=expect(call(HttpMethod.PUT,path(id),body(order(),"100")),200);assertThat(late.path("state").asText()).isEqualTo("CLOSED");assertThat(late.path("amountCents").isNull()).isTrue();expect(call(HttpMethod.POST,path(id)+"/pay",""),409);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_payment WHERE intent_id=?",Long.class,id)).isZero();assertThat(expect(call(HttpMethod.GET,path(id),""),200)).isEqualTo(closed);}
 @Test void paidReceiptIsImmutableAndCloseCannotUndoPayment()throws Exception{String id=id();expect(call(HttpMethod.PUT,path(id),body(order(),"4500")),201);var paid=expect(call(HttpMethod.POST,path(id)+"/pay",""),200);assertThat(paid.path("state").asText()).isEqualTo("PAID");String payload=paid.path("receipt").path("payload").asText(),signature=paid.path("receipt").path("signature").asText();assertThat(signatures.equal(signatures.event(payload),signature)).isTrue();assertThat(signatures.equal(signatures.event(payload+" "),signature)).isFalse();assertThat(expect(call(HttpMethod.POST,path(id)+"/pay",""),200)).isEqualTo(paid);assertThat(expect(call(HttpMethod.POST,path(id)+"/close",""),200)).isEqualTo(paid);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_payment WHERE intent_id=?",Long.class,id)).isOne();}
 @Test void paymentAndCloseRaceHasOneTerminalState()throws Exception{String id=id();expect(call(HttpMethod.PUT,path(id),body(order(),"1000")),201);var barrier=new CyclicBarrier(2);try(var pool=Executors.newFixedThreadPool(2)){var pay=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return call(HttpMethod.POST,path(id)+"/pay","");});var close=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return call(HttpMethod.POST,path(id)+"/close","");});var p=pay.get(15,TimeUnit.SECONDS);var c=expect(close.get(15,TimeUnit.SECONDS),200);if(c.path("state").asText().equals("PAID")){expect(p,200);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_payment WHERE intent_id=?",Long.class,id)).isOne();}else{assertThat(c.path("state").asText()).isEqualTo("CLOSED");expect(p,409);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_payment WHERE intent_id=?",Long.class,id)).isZero();}}}
 @Test void signaturesBindBodyPathTimeAndNonce()throws Exception{String id=id(),path=path(id),body=body(order(),"100");long now=Instant.now().getEpochSecond();var headers=signed(HttpMethod.PUT,path,body,now,UUID.randomUUID().toString());expect(http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class),201);expect(http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body,headers),String.class),401);var wrongPath=signed(HttpMethod.PUT,path,body,now,UUID.randomUUID().toString());expect(http.exchange(path(id()),HttpMethod.PUT,new HttpEntity<>(body,wrongPath),String.class),401);String expiredPath=path(id());var expired=signed(HttpMethod.PUT,expiredPath,body,now-120,UUID.randomUUID().toString());expect(http.exchange(expiredPath,HttpMethod.PUT,new HttpEntity<>(body,expired),String.class),401);var bad=signed(HttpMethod.PUT,path,body,now,UUID.randomUUID().toString());expect(http.exchange(path,HttpMethod.PUT,new HttpEntity<>(body.replace("100","101"),bad),String.class),401);expect(http.getForEntity(path,String.class),401);}
 @Test void appCannotDdlOrReadTradeSchemaAndMigrationIsRepeatable(){assertThatThrownBy(()->jdbc.queryForList("SELECT * FROM commerceflow_trade.sentinel")).isInstanceOf(org.springframework.dao.DataAccessException.class);assertThatThrownBy(()->jdbc.execute("CREATE TABLE forbidden_table(id INT)")).isInstanceOf(org.springframework.dao.DataAccessException.class);assertThat(Flyway.configure().dataSource(MYSQL.getJdbcUrl(),"provider_migrator",MIGRATOR).locations("classpath:db/provider").cleanDisabled(true).load().migrate().migrationsExecuted).isZero();assertThatThrownBy(()->jdbc.update("INSERT INTO provider_intent(id,state,creation_token) VALUES (?,'OPEN',?)",id(),UUID.randomUUID().toString())).isInstanceOf(org.springframework.dao.DataAccessException.class);}
 @Test void failedLedgerWriteRollsBackPaidTransition()throws Exception{String id=id();expect(call(HttpMethod.PUT,path(id),body(order(),"1000")),201);try(var c=DriverManager.getConnection(MYSQL.getJdbcUrl(),"root",MYSQL.getPassword());var s=c.createStatement()){s.execute("ALTER TABLE provider_payment ADD CONSTRAINT fixture_ledger_failure CHECK(intent_id<>'"+id+"')");try{expect(call(HttpMethod.POST,path(id)+"/pay",""),503);assertThat(expect(call(HttpMethod.GET,path(id),""),200).path("state").asText()).isEqualTo("OPEN");}finally{s.execute("ALTER TABLE provider_payment DROP CHECK fixture_ledger_failure");}}assertThat(expect(call(HttpMethod.POST,path(id)+"/pay",""),200).path("state").asText()).isEqualTo("PAID");}
 @Test void packagedProviderRunsSeparatelyAndSharesOnlyItsOwnDurableLedger()throws Exception{
  String id=id();expect(call(HttpMethod.PUT,path(id),body(order(),"4500")),201);var paid=expect(call(HttpMethod.POST,path(id)+"/pay",""),200);
  Path root=Path.of(System.getProperty("commerceflow.root")),jar=root.resolve("backend/payment-simulator/target/payment-simulator-0.1.0-SNAPSHOT.jar"),log=root.resolve("backend/payment-simulator/target/provider-jar-smoke.log");
  String javaExecutable=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString();
  var builder=new ProcessBuilder(javaExecutable,"-jar",jar.toString(),"--spring.profiles.active=provider","--server.port=0").redirectErrorStream(true).redirectOutput(log.toFile());
  builder.environment().put("PROVIDER_DB_URL",MYSQL.getJdbcUrl());builder.environment().put("PROVIDER_DB_USER","provider_app");builder.environment().put("PROVIDER_DB_PASSWORD",APP);builder.environment().put("PROVIDER_SIGNING_KEY_BASE64",Base64.getEncoder().encodeToString(KEY));
  Process process=builder.start();
  try{int port=0;long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);while(System.nanoTime()<deadline&&process.isAlive()){
    if(Files.exists(log)){var match=java.util.regex.Pattern.compile("Tomcat started on port (\\d+)").matcher(Files.readString(log));if(match.find()){port=Integer.parseInt(match.group(1));break;}}Thread.sleep(100);
   }assertThat(port).as("packaged provider startup; see target/provider-jar-smoke.log").isPositive();assertThat(process.pid()).isNotEqualTo(ProcessHandle.current().pid());
   var headers=signed(HttpMethod.GET,path(id),"",Instant.now().getEpochSecond(),UUID.randomUUID().toString());var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+port+path(id))).GET();headers.forEach((name,values)->values.forEach(v->request.header(name,v)));
   var response=java.net.http.HttpClient.newHttpClient().send(request.build(),java.net.http.HttpResponse.BodyHandlers.ofString());assertThat(response.statusCode()).isEqualTo(200);assertThat(json.readTree(response.body())).isEqualTo(paid);
   assertThat(expect(http.exchange(path(id),HttpMethod.GET,new HttpEntity<>("",headers),String.class),401).path("code").asText()).isEqualTo("PROVIDER_REQUEST_REPLAY");
   if(System.getProperty("os.name").startsWith("Windows")){
    Path env=Files.createTempFile(jar.getParent(),"provider-key-",".env"),toolLog=jar.getParent().resolve("provider-tool-smoke.log");
    try{Files.writeString(env,"PROVIDER_SIGNING_KEY_BASE64="+Base64.getEncoder().encodeToString(KEY));var command=new ProcessBuilder("pwsh","-NoProfile","-File",root.resolve("scripts/provider-request.ps1").toString(),"-Method","get","-Path",path(id),"-Port",Integer.toString(port),"-EnvFile",env.toString(),"-AsJson").redirectErrorStream(true).redirectOutput(toolLog.toFile()).start();try{assertThat(command.waitFor(20,TimeUnit.SECONDS)).isTrue();assertThat(command.exitValue()).as("PowerShell helper; see target/provider-tool-smoke.log").isZero();assertThat(json.readTree(Files.readString(toolLog))).isEqualTo(paid);}finally{command.destroyForcibly();}}
    finally{Files.deleteIfExists(env);}System.out.println("DAY15 windowsPowerShellSignedRequest=true");
   }
   System.out.println("DAY15 separateJar=true persistedPaidReceiptEqual=true crossProcessNonceReplayRejected=true");
  }finally{process.destroy();if(!process.waitFor(10,TimeUnit.SECONDS)){process.destroyForcibly();assertThat(process.waitFor(5,TimeUnit.SECONDS)).isTrue();}}
 }
}
