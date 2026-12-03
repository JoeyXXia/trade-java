package dev.commerceflow.trade.infrastructure;
import java.util.*;
import java.util.concurrent.*;
import java.time.Instant;
import com.fasterxml.jackson.databind.*;
import dev.commerceflow.trade.pricing.PricingService;
import dev.commerceflow.trade.pricing.PricingTypes.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT) @ActiveProfiles({"database","payments"}) @Testcontainers
class PaymentFlowIT {
 static Process providerProcess;
 @Container static final MySQLContainer<?> PROVIDER=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql")).withDatabaseName("provider_day16").withUsername("provider_test").withPassword("container-only");
 static int startProvider(String key){try{
  if(!PROVIDER.isRunning())PROVIDER.start();
  var root=java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath();while(!java.nio.file.Files.isDirectory(root.resolve("deploy")))root=root.getParent();
  Flyway.configure().dataSource(PROVIDER.getJdbcUrl(),PROVIDER.getUsername(),PROVIDER.getPassword()).locations("filesystem:"+root.resolve("backend/payment-simulator/src/main/resources/db/provider")).load().migrate();
  var log=java.nio.file.Files.createTempFile("day16-provider-",".log");
  var process=new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"),"bin","java").toString(),"-jar",root.resolve("backend/payment-simulator/target/payment-simulator-0.1.0-SNAPSHOT.jar").toString(),"--spring.profiles.active=provider","--server.port=0");
  process.environment().put("PROVIDER_DB_URL",PROVIDER.getJdbcUrl());process.environment().put("PROVIDER_DB_USER",PROVIDER.getUsername());process.environment().put("PROVIDER_DB_PASSWORD",PROVIDER.getPassword());process.environment().put("PROVIDER_SIGNING_KEY_BASE64",key);
  providerProcess=process.redirectErrorStream(true).redirectOutput(log.toFile()).start();long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
  while(System.nanoTime()<until){var match=java.util.regex.Pattern.compile("Tomcat started on port ([0-9]+)").matcher(java.nio.file.Files.readString(log));if(match.find())return Integer.parseInt(match.group(1));if(!providerProcess.isAlive())throw new IllegalStateException("Provider exited; inspect "+log);Thread.sleep(100);}
  throw new IllegalStateException("Provider startup timeout; inspect "+log);
 }catch(Exception e){if(providerProcess!=null)providerProcess.destroy();throw new IllegalStateException(e);}}
 @AfterAll static void stopProvider(){if(providerProcess!=null)providerProcess.destroy();}
 @Container static final MySQLContainer<?> MYSQL=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql")).withDatabaseName("cf_orders").withUsername("pricing_test").withPassword("container-only");
 @DynamicPropertySource static void props(DynamicPropertyRegistry p){if(!MYSQL.isRunning())MYSQL.start();Flyway.configure().dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()).locations("classpath:db/migration").cleanDisabled(true).load().migrate();p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword);byte[] key=new byte[64];new java.security.SecureRandom().nextBytes(key);p.add("commerceflow.jwt-secret-base64",()->Base64.getEncoder().encodeToString(key));p.add("commerceflow.payment.signing-key-base64",()->Base64.getEncoder().encodeToString(key));int port=startProvider(Base64.getEncoder().encodeToString(key));p.add("commerceflow.payment.provider-url",()->"http://127.0.0.1:"+port);}
 @Autowired JdbcTemplate jdbc;@Autowired TestRestTemplate http;@Autowired ObjectMapper json;@Autowired PricingService pricing;@Autowired PlatformTransactionManager manager;
 record User(long id,String token){@Override public String toString(){return "User[REDACTED]";}}
 User admin,buyer,other;long a,b;
 User user(String role)throws Exception{String name="price"+UUID.randomUUID().toString().replace("-","");var body=Map.of("loginName",name,"password","fixture-password-123");assertThat(http.postForEntity("/api/auth/register",body,String.class).getStatusCode().value()).isEqualTo(201);var value=json.readTree(http.postForEntity("/api/auth/login",body,String.class).getBody());long id=value.path("user").path("id").asLong();jdbc.update("UPDATE app_user SET role=? WHERE id=?",role,id);return new User(id,value.path("accessToken").asText());}
 ResponseEntity<String> post(User user,String path,Object body){var h=new HttpHeaders();h.setContentType(MediaType.APPLICATION_JSON);if(user!=null)h.setBearerAuth(user.token());return http.exchange(path,HttpMethod.POST,new HttpEntity<>(body,h),String.class);}
 JsonNode expect(ResponseEntity<String> response,int status)throws Exception{assertThat(response.getStatusCode().value()).isEqualTo(status);return json.readTree(response.getBody());}
 @BeforeEach void fixture()throws Exception{admin=user("ADMIN");buyer=user("BUYER");other=user("BUYER");a=sku(1000);b=sku(2000);expect(post(admin,"/api/admin/inventory/skus/"+a,Map.of("physical","10","reason","fixture")),201);expect(post(admin,"/api/admin/inventory/skus/"+b,Map.of("physical","10","reason","fixture")),201);}
 long sku(long price){String code=UUID.randomUUID().toString();jdbc.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",code,admin.id(),admin.id());long parent=jdbc.queryForObject("SELECT id FROM catalog_product WHERE title=?",Long.class,code);jdbc.update("INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,?,'fixture',?,?,?)",parent,code,price,admin.id(),admin.id());return jdbc.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?",Long.class,code);}
 Map<String,Object> campaign(int supply){return Map.of("title","threshold coupon","thresholdCents","3000","discountCents","500","supply",supply,"expiresAt",Instant.now().plusSeconds(3600).toString());}
 long campaignId(int supply)throws Exception{return Long.parseLong(expect(post(admin,"/api/admin/coupons",campaign(supply)),201).path("id").asText());}
 long claim(User u,long campaign)throws Exception{return Long.parseLong(expect(post(u,"/api/coupons/"+campaign+"/claim",null),200).path("id").asText());}
 Request request(Long claim){return new Request(List.of(new Item(Long.toString(b),1),new Item(Long.toString(a),2)),claim==null?null:Long.toString(claim));}
 Price reserve(long order,Request request){return new TransactionTemplate(manager).execute(s->pricing.reserve(order,buyer.id(),request));}
 @Autowired dev.commerceflow.trade.payments.PaymentStore payments;
 @Autowired dev.commerceflow.trade.payments.PaymentProtocol protocol;
 long create(Long coupon)throws Exception{var h=new HttpHeaders();h.setBearerAuth(buyer.token());h.set("Idempotency-Key",UUID.randomUUID().toString());h.setContentType(MediaType.APPLICATION_JSON);return Long.parseLong(expect(http.exchange("/api/orders",HttpMethod.POST,new HttpEntity<>(Map.of("pricing",request(coupon),"receiver","fixture","address","fixture"),h),String.class),201).path("id").asText());}
 Map<String,Object> event(long order){var p=payments.prepare(order,buyer.id());return new TreeMap<>(Map.of("eventId",UUID.randomUUID().toString(),"paymentId",UUID.randomUUID().toString(),"schemaVersion",1,"eventType","PAYMENT_SUCCEEDED","intentId",p.intentId(),"orderId",Long.toString(order),"amountCents",p.amountCents(),"currency","CNY","paidAt",Instant.now().toString()));}
 ResponseEntity<String> callback(Map<String,Object> event,boolean signed)throws Exception{String raw=json.writeValueAsString(event);var h=new HttpHeaders();h.setContentType(MediaType.APPLICATION_JSON);h.set("X-Provider-Event-Signature",signed?protocol.event(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)):"0".repeat(64));return http.exchange("/api/payments/provider-callback",HttpMethod.POST,new HttpEntity<>(raw,h),String.class);}
 @Test void concurrentRepeatIsAtomicAndDoesNotDeductStock()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);var e=event(id);var before=jdbc.queryForMap("SELECT physical,reserved FROM inventory_stock WHERE sku_id=?",a);try(var pool=Executors.newFixedThreadPool(2)){var x=pool.submit(()->callback(e,true));var y=pool.submit(()->callback(e,true));expect(x.get(15,TimeUnit.SECONDS),200);expect(y.get(15,TimeUnit.SECONDS),200);}expect(callback(e,true),200);assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("USED");assertThat(jdbc.queryForMap("SELECT physical,reserved FROM inventory_stock WHERE sku_id=?",a)).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment WHERE order_id=?",Long.class,id)).isOne();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox WHERE order_id=? AND event_type='ORDER_PAID'",Long.class,id)).isOne();}
 @Test void forgeryWrongAmountCurrencyAndUnsupportedLateEventHaveNoEffect()throws Exception{long id=create(null);var e=event(id);expect(callback(e,false),401);e.put("amountCents","1");expect(callback(e,true),409);e=event(id);e.put("currency","USD");expect(callback(e,true),409);e=event(id);e.put("eventType","PAYMENT_CLOSED");expect(callback(e,true),400);assertThat(jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,id)).isEqualTo("PENDING_PAYMENT");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment WHERE order_id=?",Long.class,id)).isZero();}
 @Test void finalWriteFailureRollsBackThenSameEventRecovers()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);var e=event(id);jdbc.execute("ALTER TABLE trade_outbox ADD CONSTRAINT payment_fixture_failure CHECK(event_type<>'ORDER_PAID' OR order_id<>"+id+")");try{expect(callback(e,true),503);assertThat(jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,id)).isEqualTo("PENDING_PAYMENT");assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("RESERVED");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment WHERE order_id=?",Long.class,id)).isZero();}finally{jdbc.execute("ALTER TABLE trade_outbox DROP CHECK payment_fixture_failure");}expect(callback(e,true),200);}
 @Test void paymentIdCannotCrossOrders()throws Exception{long id=create(null);var e=event(id);expect(callback(e,true),200);long second=create(null);var next=event(second);next.put("paymentId",e.get("paymentId"));expect(callback(next,true),409);assertThat(jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,second)).isEqualTo("PENDING_PAYMENT");}
 @Test void realSeparateProviderJarPaymentAndRetryUseSameLedger()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);var result=expect(post(buyer,"/api/orders/"+id+"/payment",null),200);assertThat(result.path("state").asText()).isEqualTo("PAID");assertThat(expect(post(buyer,"/api/orders/"+id+"/payment",null),200)).isEqualTo(result);assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("USED");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment WHERE order_id=?",Long.class,id)).isOne();System.out.println("DAY16 real separate provider JAR -> Trade PAID, repeated buyer HTTP returns same payment");} @Test void realProviderFailureRetainsHoldsAndSameIntentRecovers()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);try(var connection=java.sql.DriverManager.getConnection(PROVIDER.getJdbcUrl(),PROVIDER.getUsername(),PROVIDER.getPassword());var sql=connection.createStatement()){
 sql.execute("ALTER TABLE provider_intent ADD CONSTRAINT fixture_provider_failure CHECK(id<>'pay_order_"+id+"')");
 try{expect(post(buyer,"/api/orders/"+id+"/payment",null),503);assertThat(jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,id)).isEqualTo("PENDING_PAYMENT");assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("RESERVED");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(2);assertThat(jdbc.queryForObject("SELECT intent_id FROM trade_payment_attempt WHERE order_id=?",String.class,id)).isEqualTo("pay_order_"+id);}finally{sql.execute("ALTER TABLE provider_intent DROP CHECK fixture_provider_failure");}
 assertThat(expect(post(buyer,"/api/orders/"+id+"/payment",null),200).path("state").asText()).isEqualTo("PAID");}}}


