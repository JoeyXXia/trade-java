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
class OrderClosureIT {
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
 @DynamicPropertySource static void props(DynamicPropertyRegistry p){if(!MYSQL.isRunning())MYSQL.start();Flyway.configure().dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()).locations("classpath:db/migration").cleanDisabled(true).load().migrate();p.add("commerceflow.payment.closure-sweep-ms",()->"3600000");p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword);byte[] key=new byte[64];new java.security.SecureRandom().nextBytes(key);p.add("commerceflow.jwt-secret-base64",()->Base64.getEncoder().encodeToString(key));p.add("commerceflow.payment.signing-key-base64",()->Base64.getEncoder().encodeToString(key));int port=startProvider(Base64.getEncoder().encodeToString(key));p.add("commerceflow.payment.provider-url",()->"http://127.0.0.1:"+port);}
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
 @Autowired dev.commerceflow.trade.payments.OrderClosure closure;
 @Autowired dev.commerceflow.trade.payments.ClosureStore closing;
 @Autowired dev.commerceflow.trade.payments.ProviderClient provider;
 void expire(long id){jdbc.update("UPDATE trade_order SET created_at=CURRENT_TIMESTAMP-INTERVAL 16 MINUTE WHERE id=?",id);}
 void state(long id,String state){assertThat(jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,id)).isEqualTo(state);}
 @Test void closeBeforeCreateIsPermanentAndReleasesExactlyOnce()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);expire(id);assertThat(closure.close(id,buyer.id()).state()).isEqualTo("CLOSED");closure.close(id,buyer.id());assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("AVAILABLE");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isZero();assertThat(jdbc.queryForObject("SELECT physical FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(10);expect(post(buyer,"/api/orders/"+id+"/payment",null),409);var e=Map.of("orderId",Long.toString(id),"amountCents","4500","currency","CNY");provider.request("PUT","/api/provider/intents/pay_order_"+id,json.writeValueAsBytes(e));assertThatThrownBy(()->provider.request("POST","/api/provider/intents/pay_order_"+id+"/pay",new byte[0])).isInstanceOf(dev.commerceflow.trade.payments.PaymentTypes.Conflict.class);}
 @Test void providerPaidBeforeLocalCallbackWinsOverClosing()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);var p=payments.prepare(id,buyer.id());provider.pay(p);expire(id);assertThat(closure.close(id,buyer.id()).state()).isEqualTo("PAID");assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("USED");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(2);}
 @Test void unknownProviderFailureKeepsClosingAndHoldsUntilRetry()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);expire(id);try(var c=java.sql.DriverManager.getConnection(PROVIDER.getJdbcUrl(),PROVIDER.getUsername(),PROVIDER.getPassword());var sql=c.createStatement()){sql.execute("ALTER TABLE provider_intent ADD CONSTRAINT fixture_close_failure CHECK(id<>'pay_order_"+id+"')");try{assertThatThrownBy(()->closure.close(id,buyer.id())).isInstanceOf(dev.commerceflow.trade.payments.PaymentTypes.Unavailable.class);state(id,"CLOSING");assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("RESERVED");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(2);}finally{sql.execute("ALTER TABLE provider_intent DROP CHECK fixture_close_failure");}}assertThat(closure.close(id,buyer.id()).state()).isEqualTo("CLOSED");}
 @Test void releaseFailureRollsBackCouponAndStockAndRecovers()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);expire(id);jdbc.execute("ALTER TABLE trade_order ADD CONSTRAINT fixture_closed_failure CHECK(buyer_id<>"+buyer.id()+" OR state<>'CLOSED')");try{assertThatThrownBy(()->closure.close(id,buyer.id())).isInstanceOf(org.springframework.dao.DataAccessException.class);state(id,"CLOSING");assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("RESERVED");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(2);}finally{jdbc.execute("ALTER TABLE trade_order DROP CHECK fixture_closed_failure");}assertThat(closure.close(id,buyer.id()).state()).isEqualTo("CLOSED");}
 @Test void earlyCloseIsRejectedAndWrongBuyerCannotAccess()throws Exception{long id=create(null);assertThatThrownBy(()->closure.close(id,buyer.id())).isInstanceOf(dev.commerceflow.trade.payments.PaymentTypes.Conflict.class);assertThatThrownBy(()->closure.close(id,other.id())).isInstanceOf(dev.commerceflow.trade.catalog.CatalogTypes.Missing.class);state(id,"PENDING_PAYMENT");}
 @Test void paymentAndClosureRaceConvergesToProviderWinner()throws Exception{long coupon=claim(buyer,campaignId(3)),id=create(coupon);var p=payments.prepare(id,buyer.id());expire(id);try(var pool=Executors.newFixedThreadPool(2)){var barrier=new CyclicBarrier(2);var pay=pool.submit(()->{barrier.await();try{return provider.pay(p).toString();}catch(dev.commerceflow.trade.payments.PaymentTypes.Conflict e){return "CLOSED";}});var close=pool.submit(()->{barrier.await();return closure.close(id,buyer.id());});pay.get(20,TimeUnit.SECONDS);close.get(20,TimeUnit.SECONDS);}var finalState=closure.close(id,buyer.id()).state();assertThat(finalState).isIn("PAID","CLOSED");boolean paid=finalState.equals("PAID");assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo(paid?"USED":"AVAILABLE");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(paid?2:0);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment WHERE order_id=?",Long.class,id)).isEqualTo(paid?1:0);}
 @Autowired dev.commerceflow.trade.payments.ClosureSweep sweep;
 @Test void sweepClosesExpiredAndLeavesFreshOrders()throws Exception{long expired=create(null),fresh=create(null);expire(expired);sweep.sweep();state(expired,"CLOSED");state(fresh,"PENDING_PAYMENT");}
 @Autowired dev.commerceflow.trade.payments.ClosureStore closureStore;
 @Test void expiredScannerThenLateOldCompletionReleasesOnlyOnce()throws Exception {
  long coupon=claim(buyer,campaignId(3)),id=create(coupon);expire(id);
  var first=new dev.commerceflow.trade.reconciliation.ScanCoordinator(jdbc,manager,5);
  var old=first.claim(dev.commerceflow.trade.reconciliation.ScanCoordinator.Task.CLOSURE).orElseThrow();
  closureStore.begin(id,buyer.id());
  OutboxDatabaseFixture.await(()->!first.owned(old));
  var next=new dev.commerceflow.trade.reconciliation.ScanCoordinator(jdbc,manager,30);
  new dev.commerceflow.trade.payments.ClosureSweep(jdbc,closure,next).sweep();state(id,"CLOSED");
  closureStore.finish(id,buyer.id());
  assertThat(first.finish(old,new dev.commerceflow.trade.reconciliation.ScanCoordinator.Result(1,0),null)).isFalse();
  assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isZero();
  assertThat(jdbc.queryForObject("SELECT physical FROM inventory_stock WHERE sku_id=?",Long.class,a)).isEqualTo(10);
  assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_event WHERE order_id=? AND kind='RELEASE'",Integer.class,id)).isEqualTo(2);
  assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("AVAILABLE");
  assertThat(jdbc.queryForObject("SELECT outcome FROM scan_task_run WHERE token=?",String.class,old.token())).isEqualTo("EXPIRED");
  System.out.println("DAY26 BUSINESS realProviderClosed=true oldLeaseExpired=true freshScannerClosed=true lateOldFinishIdempotent=true releaseRows=2 reserved=0 staleAuditRejected=true");
 }
}


