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

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT) @ActiveProfiles("database") @Testcontainers
class OrderCreationIT {
 @Container static final MySQLContainer<?> MYSQL=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql")).withDatabaseName("cf_orders").withUsername("pricing_test").withPassword("container-only");
 @DynamicPropertySource static void props(DynamicPropertyRegistry p){if(!MYSQL.isRunning())MYSQL.start();Flyway.configure().dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()).locations("classpath:db/migration").cleanDisabled(true).load().migrate();p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword);byte[] key=new byte[64];new java.security.SecureRandom().nextBytes(key);p.add("commerceflow.jwt-secret-base64",()->Base64.getEncoder().encodeToString(key));}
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
 @AfterEach void reconcile(){assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_campaign c WHERE issued<>(SELECT COUNT(*) FROM coupon_claim x WHERE x.campaign_id=c.id)",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM coupon_claim c LEFT JOIN price_snapshot p ON p.order_id=c.reserved_order AND p.coupon_claim_id=c.id AND p.buyer_id=c.buyer_id WHERE c.state='RESERVED' AND p.order_id IS NULL",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM price_snapshot p WHERE subtotal_cents<>(SELECT COALESCE(SUM(unit_price_cents*quantity),0) FROM price_snapshot_line l WHERE l.order_id=p.order_id)",Long.class)).isZero();}

 Map<String,Object> facts(){
  var result=new TreeMap<String,Object>();
  for(var entry:Map.of("orders","SELECT COUNT(*) FROM trade_order WHERE buyer_id=?","priceHeaders","SELECT COUNT(*) FROM price_snapshot WHERE buyer_id=?","priceLines","SELECT COUNT(*) FROM price_snapshot_line l JOIN price_snapshot p ON p.order_id=l.order_id WHERE p.buyer_id=?","inventoryHeaders","SELECT COUNT(*) FROM inventory_reservation WHERE buyer_id=?","inventoryLines","SELECT COUNT(*) FROM inventory_reservation_line l JOIN inventory_reservation r ON r.order_id=l.order_id WHERE r.buyer_id=?","inventoryEvents","SELECT COUNT(*) FROM inventory_event WHERE actor_user_id=? AND kind='RESERVE'","keys","SELECT COUNT(*) FROM order_request WHERE buyer_id=?","outbox","SELECT COUNT(*) FROM trade_outbox e JOIN trade_order o ON o.id=e.order_id WHERE o.buyer_id=?").entrySet())result.put(entry.getKey(),jdbc.queryForObject(entry.getValue(),Long.class,buyer.id()));
  result.put("claimsAvailable",jdbc.queryForObject("SELECT COUNT(*) FROM coupon_claim WHERE buyer_id=? AND state='AVAILABLE'",Long.class,buyer.id()));result.put("claimsReserved",jdbc.queryForObject("SELECT COUNT(*) FROM coupon_claim WHERE buyer_id=? AND state='RESERVED'",Long.class,buyer.id()));
  result.put("amounts",jdbc.queryForList("SELECT subtotal_cents,discount_cents,shipping_cents,payable_cents FROM price_snapshot WHERE buyer_id=? ORDER BY order_id",buyer.id()));
  result.put("stockA",jdbc.queryForMap("SELECT physical,reserved,physical-reserved AS available,version FROM inventory_stock WHERE sku_id=?",a));result.put("stockB",jdbc.queryForMap("SELECT physical,reserved,physical-reserved AS available,version FROM inventory_stock WHERE sku_id=?",b));return result;
 }
 void evidence(String stage,Map<String,Object> facts)throws Exception{System.out.println("DAY14 "+stage+" "+json.writeValueAsString(facts));}
 @AfterEach void lineAndEventFacts(){
  assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM price_snapshot_line p JOIN trade_order o ON o.id=p.order_id LEFT JOIN inventory_reservation_line l ON l.order_id=p.order_id AND l.sku_id=p.sku_id WHERE l.sku_id IS NULL OR l.quantity<>p.quantity OR l.state<>'RESERVED'",Long.class)).isZero();
  assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_reservation_line l JOIN trade_order o ON o.id=l.order_id LEFT JOIN price_snapshot_line p ON p.order_id=l.order_id AND p.sku_id=l.sku_id WHERE p.sku_id IS NULL",Long.class)).isZero();
  assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox e JOIN price_snapshot p ON p.order_id=e.order_id WHERE NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.eventId'))<=>e.event_id) OR NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.orderId'))<=>CAST(e.order_id AS CHAR)) OR NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.payableCents'))<=>CAST(p.payable_cents AS CHAR)) OR NOT(JSON_UNQUOTE(JSON_EXTRACT(e.payload,'$.currency'))<=>'CNY')",Long.class)).isZero();
 }
 Object body(Long claim){return Map.of("pricing",request(claim),"receiver","fixture recipient","address","fixture shipping address");}
 ResponseEntity<String> order(User u,String key,Object body){var h=new HttpHeaders();h.setContentType(MediaType.APPLICATION_JSON);if(u!=null)h.setBearerAuth(u.token());if(key!=null)h.set("Idempotency-Key",key);return http.exchange("/api/orders",HttpMethod.POST,new HttpEntity<>(body,h),String.class);}
 ResponseEntity<String> get(User u,String path){var h=new HttpHeaders();h.setBearerAuth(u.token());return http.exchange(path,HttpMethod.GET,new HttpEntity<>(h),String.class);}
 @AfterEach void orderFacts(){assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order o WHERE NOT EXISTS(SELECT 1 FROM order_request r WHERE r.order_id=o.id AND r.buyer_id=o.buyer_id) OR NOT EXISTS(SELECT 1 FROM price_snapshot p WHERE p.order_id=o.id AND p.buyer_id=o.buyer_id) OR NOT EXISTS(SELECT 1 FROM inventory_reservation r WHERE r.order_id=o.id AND r.buyer_id=o.buyer_id) OR (SELECT COUNT(*) FROM trade_outbox b WHERE b.order_id=o.id)<>1",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_stock s WHERE reserved<>COALESCE((SELECT SUM(quantity) FROM inventory_reservation_line l WHERE l.sku_id=s.sku_id AND l.state='RESERVED'),0)",Long.class)).isZero();}
 @Test void sameKeyConcurrentCanonicalRequestsCreateOneOrderAndChangedRequestConflicts()throws Exception{long coupon=claim(buyer,campaignId(3));var barrier=new CyclicBarrier(2);String key=UUID.randomUUID().toString();try(var pool=Executors.newFixedThreadPool(2)){var x=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return order(buyer,key,body(coupon));});var reversed=new Request(List.of(new Item(Long.toString(a),2),new Item(Long.toString(b),1)),Long.toString(coupon));var y=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return order(buyer,key,Map.of("pricing",reversed,"receiver"," fixture recipient ","address","fixture shipping address"));});var rx=x.get(20,TimeUnit.SECONDS);var ry=y.get(20,TimeUnit.SECONDS);assertThat(List.of(rx.getStatusCode().value(),ry.getStatusCode().value())).containsExactlyInAnyOrder(200,201);String id=json.readTree(rx.getBody()).path("id").asText();assertThat(json.readTree(ry.getBody()).path("id").asText()).isEqualTo(id);expect(order(buyer,key,Map.of("pricing",request(coupon),"receiver","changed","address","fixture shipping address")),409);assertThat(expect(get(buyer,"/api/orders/"+id),200).path("price").path("payableCents").asText()).isEqualTo("4500");expect(get(other,"/api/orders/"+id),404);}}
 @Test void keyIsScopedToBuyerAndHttpCannotForgeMoneyOrOwner()throws Exception{String key=UUID.randomUUID().toString();var first=expect(order(buyer,key,body(null)),201);var second=expect(order(other,key,body(null)),201);assertThat(first.path("id").asText()).isNotEqualTo(second.path("id").asText());expect(order(null,key,body(null)),401);expect(order(admin,key,body(null)),403);expect(order(buyer,null,body(null)),400);expect(order(buyer,"short",body(null)),400);var bad=json.valueToTree(body(null));((com.fasterxml.jackson.databind.node.ObjectNode)bad).put("buyerId",other.id());expect(order(buyer,UUID.randomUUID().toString(),bad),400);((com.fasterxml.jackson.databind.node.ObjectNode)bad).remove("buyerId");((com.fasterxml.jackson.databind.node.ObjectNode)bad).put("payableCents","1");expect(order(buyer,UUID.randomUUID().toString(),bad),400);}
 @Test void secondSkuInsufficientRollsBackOrderCouponPriceInventoryAndKey()throws Exception{long coupon=claim(buyer,campaignId(2));String key=UUID.randomUUID().toString();var before=facts();evidence("stock-before",before);var tooMany=new Request(List.of(new Item(Long.toString(a),2),new Item(Long.toString(b),11)),Long.toString(coupon));expect(order(buyer,key,Map.of("pricing",tooMany,"receiver","fixture","address","fixture")),409);var after=facts();evidence("stock-after-rejected",after);assertThat(after).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order WHERE buyer_id=?",Long.class,buyer.id())).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM price_snapshot WHERE buyer_id=?",Long.class,buyer.id())).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_reservation WHERE buyer_id=?",Long.class,buyer.id())).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_request WHERE buyer_id=?",Long.class,buyer.id())).isZero();assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("AVAILABLE");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isZero();expect(order(buyer,key,body(coupon)),201);evidence("stock-after-successful-retry",facts());}
 @Test void outboxFailureRollsBackAllPreviouslyWrittenFacts()throws Exception{long coupon=claim(buyer,campaignId(2));var before=facts();evidence("outbox-before",before);long fence=jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM trade_order",Long.class);jdbc.execute("ALTER TABLE trade_outbox ADD CONSTRAINT fixture_outbox_failure CHECK(order_id<="+fence+")");try{expect(order(buyer,UUID.randomUUID().toString(),body(coupon)),503);}finally{jdbc.execute("ALTER TABLE trade_outbox DROP CHECK fixture_outbox_failure");}var after=facts();evidence("outbox-after-rejected",after);assertThat(after).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order WHERE buyer_id=?",Long.class,buyer.id())).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM price_snapshot WHERE buyer_id=?",Long.class,buyer.id())).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_reservation WHERE buyer_id=?",Long.class,buyer.id())).isZero();assertThat(jdbc.queryForObject("SELECT state FROM coupon_claim WHERE id=?",String.class,coupon)).isEqualTo("AVAILABLE");assertThat(jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,a)).isZero();}
 @Test void responseRetryUsesOriginalSnapshotEvenAfterCatalogChanges()throws Exception{String key=UUID.randomUUID().toString();var first=expect(order(buyer,key,body(null)),201);jdbc.update("UPDATE catalog_sku SET price_cents=9000 WHERE id=?",a);var replay=expect(order(buyer,key,body(null)),200);assertThat(replay).isEqualTo(first);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_request WHERE buyer_id=?",Long.class,buyer.id())).isOne();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox WHERE order_id=?",Long.class,first.path("id").asText())).isOne();}
 @Autowired dev.commerceflow.trade.inventory.OrderInventory orderInventory;

 @Test void inventoryAdapterRequiresTheTradeTransaction() {
  var before = facts();
  assertThatThrownBy(() -> orderInventory.reserve(999_999L, buyer.id(),
    List.of(new dev.commerceflow.trade.inventory.OrderInventory.Line(a, 1))))
    .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
  assertThat(facts()).isEqualTo(before);
  assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_reservation WHERE order_id=999999", Long.class)).isZero();
  System.out.println("DAY29 LOCAL_PORT missingTransactionRejected=true stockAndOrderFactsUnchanged=true");
 }

 @Test void coreAuditAcceptsRealOrderWithoutChangingFacts()throws Exception{
  long coupon=claim(buyer,campaignId(2));expect(order(buyer,UUID.randomUUID().toString(),body(coupon)),201);
  var before=facts();CoreAudit.assertZero(jdbc,manager,"created");assertThat(facts()).isEqualTo(before);
 }
 @Test void coreAuditDetectsBalanceAndAmountDriftThenRestores()throws Exception{
  long id=Long.parseLong(expect(order(buyer,UUID.randomUUID().toString(),body(null)),201).path("id").asText());
  try{
   jdbc.update("UPDATE inventory_stock SET reserved=reserved+1 WHERE sku_id=?",a);
   jdbc.update("UPDATE price_snapshot_line SET quantity=quantity+1 WHERE order_id=? AND sku_id=?",id,a);
   var counts=CoreAudit.inspect(jdbc,manager);
   assertThat(counts.get("stock_reserved")).isEqualTo(1);assertThat(counts.get("snapshot_subtotal")).isEqualTo(1);
   assertThat(counts.get("order_line_quantities")).isEqualTo(1);
  }finally{
   jdbc.update("UPDATE price_snapshot_line SET quantity=quantity-1 WHERE order_id=? AND sku_id=?",id,a);
   jdbc.update("UPDATE inventory_stock SET reserved=reserved-1 WHERE sku_id=?",a);
  }
  CoreAudit.assertZero(jdbc,manager,"restored");
  System.out.println("DAY28 NEGATIVE stock=1 subtotal=1 lines=1 restoredZero=true isolatedDatabase=true");
 }
}
