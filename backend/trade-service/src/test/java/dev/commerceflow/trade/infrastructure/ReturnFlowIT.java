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
class ReturnFlowIT {
 static Process providerProcess; static int providerPort;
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
 @DynamicPropertySource static void props(DynamicPropertyRegistry p){if(!MYSQL.isRunning())MYSQL.start();Flyway.configure().dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()).locations("classpath:db/migration").cleanDisabled(true).load().migrate();p.add("commerceflow.payment.refund-sweep-ms",()->"3600000");p.add("commerceflow.payment.closure-sweep-ms",()->"3600000");p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword);byte[] key=new byte[64];new java.security.SecureRandom().nextBytes(key);p.add("commerceflow.jwt-secret-base64",()->Base64.getEncoder().encodeToString(key));p.add("commerceflow.payment.signing-key-base64",()->Base64.getEncoder().encodeToString(key));int port=startProvider(Base64.getEncoder().encodeToString(key));providerPort=port;p.add("commerceflow.payment.provider-url",()->"http://127.0.0.1:"+port);}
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
 @Autowired dev.commerceflow.trade.payments.RefundStore refunds;
 @Autowired dev.commerceflow.trade.payments.RefundActions actions;
 @Autowired dev.commerceflow.trade.payments.RefundSweep sweep;
 @Autowired dev.commerceflow.trade.payments.ProviderClient provider;
 long paid(Long coupon)throws Exception{long id=create(coupon);expect(post(buyer,"/api/orders/"+id+"/payment",null),200);return id;}
 com.fasterxml.jackson.databind.JsonNode remoteRefund(long id)throws Exception{var r=refunds.prepare(id,buyer.id());return provider.request("PUT","/api/provider/refunds/"+r.refundId(),json.writeValueAsBytes(Map.of("intentId","pay_order_"+id,"paymentId",r.paymentId(),"amountCents",r.amountCents(),"currency","CNY")));}
 void providerCount(long id)throws Exception{try(var c=java.sql.DriverManager.getConnection(PROVIDER.getJdbcUrl(),PROVIDER.getUsername(),PROVIDER.getPassword());var sql=c.prepareStatement("SELECT COUNT(*) FROM provider_refund WHERE intent_id=?")){sql.setString(1,"pay_order_"+id);try(var rows=sql.executeQuery()){rows.next();assertThat(rows.getLong(1)).isEqualTo(1);}}}
 ResponseEntity<String> refundCallback(String raw,String signature){var h=new HttpHeaders();h.setContentType(MediaType.APPLICATION_JSON);h.set("X-Provider-Event-Signature",signature);return http.exchange("/api/payments/provider-refund-callback",HttpMethod.POST,new HttpEntity<>(raw,h),String.class);}
 ResponseEntity<String> pick(long id){return post(admin,"/api/operations/orders/"+id+"/pick",Map.of("eventId",UUID.randomUUID().toString()));}
 ResponseEntity<String> ship(long id,String event){return post(admin,"/api/operations/orders/"+id+"/ship",Map.of("eventId",event));}
 void stock(long physical,long reserved){assertThat(jdbc.queryForObject("SELECT physical FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(physical);assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(reserved);}
 ResponseEntity<String> receive(long id,String event){return post(admin,"/api/operations/orders/"+id+"/return-receipt",Map.of("eventId",event));}
 long refundable()throws Exception{long id=paid(null);expect(pick(id),200);expect(ship(id,UUID.randomUUID().toString()),200);actions.request(id,buyer.id());return id;}
 @Test void concurrentReturnRestoresPhysicalExactlyOnceAndKeepsReservedZero()throws Exception{long id=refundable();stock(8,0);String event=UUID.randomUUID().toString();try(var pool=Executors.newFixedThreadPool(2)){var gate=new CyclicBarrier(2);var x=pool.submit(()->{gate.await();return receive(id,event);});var y=pool.submit(()->{gate.await();return receive(id,event);});expect(x.get(20,TimeUnit.SECONDS),200);expect(y.get(20,TimeUnit.SECONDS),200);}expect(receive(id,UUID.randomUUID().toString()),200);stock(10,0);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM return_receipt WHERE order_id=?",Long.class,id)).isOne();assertThat(jdbc.queryForObject("SELECT state FROM inventory_reservation WHERE order_id=?",String.class,id)).isEqualTo("RETURNED");}
 @Test void earlyReceiptAndBuyerAreRejectedAndCrossOrderEventCannotBeReused()throws Exception{long id=paid(null);expect(pick(id),200);expect(ship(id,UUID.randomUUID().toString()),200);refunds.prepare(id,buyer.id());expect(receive(id,UUID.randomUUID().toString()),409);stock(8,0);expect(post(buyer,"/api/operations/orders/"+id+"/return-receipt",Map.of("eventId",UUID.randomUUID().toString())),403);actions.request(id,buyer.id());String event=UUID.randomUUID().toString();expect(receive(id,event),200);long second=refundable();expect(receive(second,event),409);assertThat(jdbc.queryForObject("SELECT return_state FROM trade_refund WHERE order_id=?",String.class,second)).isEqualTo("PENDING");}
 @Test void finalEventFailureRollsBackAllSkuRestocksAndReceipt()throws Exception{long id=refundable();String event=UUID.randomUUID().toString();jdbc.execute("ALTER TABLE trade_outbox ADD CONSTRAINT fixture_return_failure CHECK(event_type<>'ORDER_RETURNED' OR order_id<>"+id+")");try{expect(receive(id,event),503);stock(8,0);assertThat(jdbc.queryForObject("SELECT return_state FROM trade_refund WHERE order_id=?",String.class,id)).isEqualTo("PENDING");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM return_receipt WHERE order_id=?",Long.class,id)).isZero();}finally{jdbc.execute("ALTER TABLE trade_outbox DROP CHECK fixture_return_failure");}expect(receive(id,event),200);stock(10,0);}
 @Test void timelineShowsCommittedRefundAndReturnWithOwnerIsolation()throws Exception{long id=refundable();expect(receive(id,UUID.randomUUID().toString()),200);var h=new HttpHeaders();h.setBearerAuth(buyer.token());var value=expect(http.exchange("/api/orders/"+id+"/timeline",HttpMethod.GET,new HttpEntity<>(h),String.class),200);assertThat(value.path("refund").path("amount_cents").isTextual()).isTrue();assertThat(value.path("refund").path("return_state").asText()).isEqualTo("RECEIVED");assertThat(value.path("events").toString()).contains("ORDER_RETURNED","REFUND_SUCCEEDED","ORDER_SHIPPED");System.out.println("DAY21 "+json.writeValueAsString(Map.of("scenario","successful_return","stage","complete","orderState",value.path("state").asText(),"refund",value.path("refund"),"fulfillment",value.path("fulfillment"),"stock",jdbc.queryForMap("SELECT physical,reserved FROM inventory_stock WHERE sku_id=?",a),"receipts",jdbc.queryForObject("SELECT COUNT(*) FROM return_receipt WHERE order_id=?",Long.class,id),"timelineEvents",value.path("events"))));h.setBearerAuth(other.token());expect(http.exchange("/api/orders/"+id+"/timeline",HttpMethod.GET,new HttpEntity<>(h),String.class),404);CoreAudit.assertZero(jdbc,manager,"returned");}
}
