package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.*;
import dev.commerceflow.trade.flashsale.FlashSaleLoadPolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "commerceflow.inventory.pilot-enabled=true","commerceflow.inventory.delay-ms=50",
        "commerceflow.inventory.expiry-delay-ms=600000","commerceflow.flash-sale.delay-ms=50",
        "commerceflow.flash-sale.recovery-delay-ms=50","commerceflow.payment.closure-sweep-ms=600000",
        "commerceflow.payment.refund-sweep-ms=600000","commerceflow.admission.max-concurrent-writes=4",
        "commerceflow.admission.max-pending-attempts=24"})
@ActiveProfiles({"database","payments","inventory-saga","flash-sale-admission","flash-sale-orders","flash-sale-recovery"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Testcontainers
class FlashSaleLoadIT {
    @DynamicPropertySource static void properties(DynamicPropertyRegistry props) throws Exception {
        FlashSaleRecoveryIT.PROVIDER.start();
        FlashSaleRecoveryIT.properties(props);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired JwtEncoder encoder;
    @Autowired FlashSaleLoadPolicy policy;
    @Autowired ConfigurableApplicationContext context;
    @LocalServerPort int port;
    final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    record Actor(long id,String token) {}
    record Sale(long id,long sku,int quantity) {}
    record Hit(int status,String code,String id,long nanos) {}

    @AfterAll void close() throws Exception {
        // Keep Spring's context active for its afterTestClass events. Stop only this fixture's workers first.
        for(var scheduler:context.getBeansOfType(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class).values()) {
            scheduler.setWaitForTasksToCompleteOnShutdown(true);scheduler.setAwaitTerminationSeconds(10);scheduler.shutdown();
        }
        try {FlashSaleRecoveryIT.close();} finally {FlashSaleRecoveryIT.PROVIDER.stop();client.close();}
    }

    @Test @Order(1) void measureActualHttpBurstsAndNaturalAsyncCompletionAt100200500() throws Exception {
        var rounds=new ArrayList<Map<String,Object>>();
        var report=new LinkedHashMap<String,Object>();
        report.put("scope","single JVM + loopback HTTP; same-host real engines; three sequential fresh activities/SKUs; no payment or login load");
        report.put("recordedAt",Instant.now().toString());
        report.put("java",System.getProperty("java.version"));report.put("os",System.getProperty("os.name"));
        report.put("processors",Runtime.getRuntime().availableProcessors());
        report.put("maxHeapBytes",Runtime.getRuntime().maxMemory());
        var server=(org.springframework.boot.web.embedded.tomcat.TomcatWebServer)
                ((org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext)context).getWebServer();
        var protocol=(org.apache.coyote.AbstractProtocol<?>)server.getTomcat().getConnector().getProtocolHandler();
        report.put("tomcatAcceptCount",protocol.getAcceptCount());report.put("tomcatMaxConnections",protocol.getMaxConnections());
        report.put("tomcatMaxThreads",protocol.getMaxThreads());
        report.put("entryConcurrent",4);report.put("pendingPerActivity",24);report.put("saleQuotaAndPhysicalStock",4);
        report.put("workerDelaysMs",50);report.put("completionDeadlineSeconds",90);
        report.put("authFixture","Precreated distinct SQL buyers + real JwtEncoder; JWT verification and current-user SQL lookup remain in measured HTTP path; no tokens recorded");
        report.put("rounds",rounds);
        Path output=TestImages.repositoryRoot().resolve("backend/trade-service/target/day41-flash-sale-load.json");
        for(int callers:new int[]{100,200,500}) {
            var result=measure(callers);rounds.add(result);
            json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(),report); // Preserve actual failures before assertions.
            assertThat((int)result.get("httpErrors")).as("unexpected HTTP/transport outcomes; see raw measurement").isZero();
            assertThat((int)result.get("checkoutErrors")).isZero();
            assertThat((int)result.get("unresolved")).isZero();
            assertThat((int)result.get("accepted")).isPositive();
            assertThat((int)result.get("durableAttempts")).isEqualTo((int)result.get("accepted"));
            assertThat((int)result.get("pendingAfterIngress")).isLessThanOrEqualTo(24);
            int orders=(int)result.get("confirmedOrders");
            assertThat(orders).isEqualTo(4);
            assertThat((int)result.get("allocated")).isEqualTo(orders);
            assertThat((int)result.get("remoteReserved")).isEqualTo(orders);
            assertThat((int)result.get("remotePhysical")).isEqualTo(4);
            for(String field:List.of("reservationLines","inventoryReserveEvents","inventoryReservedDelta","inventoryCommandReceipts"))
                assertThat((int)result.get(field)).as(field).isEqualTo(orders);
            assertThat((int)result.get("qualified")).isEqualTo(orders);
            assertThat((int)result.get("outbox")).isEqualTo(orders);
            assertThat((int)result.get("inbox")).isEqualTo(orders);
            assertThat((int)result.get("released")+orders).isEqualTo((int)result.get("durableAttempts"));
            assertThat(policy.snapshot().lifetimePeak()).isLessThanOrEqualTo(4);
            assertThat(policy.snapshot().active()).isZero();
            result.put("assertionsPassed",true);json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(),report);
            System.out.println("DAY41 LOAD callers="+callers+" accepted="+result.get("accepted")+" confirmed="+orders+" rejected="+result.get("expectedRejected")+" errors="+result.get("httpErrors")+" unresolved="+result.get("unresolved"));
        }
        System.out.println("DAY41 LOAD_REPORT "+json.writeValueAsString(report));
    }

    private Map<String,Object> measure(int callers) throws Exception {
        Actor admin=actor("ADMIN");Sale sale=sale(admin,4);
        var actors=new ArrayList<Actor>();for(int i=0;i<callers;i++) actors.add(actor("BUYER"));
        var ready=new CountDownLatch(callers);var start=new CountDownLatch(1);var hits=new ArrayList<Hit>();
        long began;
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var futures=new ArrayList<Future<Hit>>();
            for(Actor actor:actors) futures.add(pool.submit(()->{ready.countDown();start.await();return ingress(actor,sale.id());}));
            assertThat(ready.await(20,TimeUnit.SECONDS)).isTrue();began=System.nanoTime();start.countDown();
            for(var future:futures) hits.add(future.get(20,TimeUnit.SECONDS));
        }
        double ingressMs=(System.nanoTime()-began)/1_000_000.0;
        var outcomes=new TreeMap<String,Integer>();int accepted=0,rejected=0,errors=0;
        var allMicros=new ArrayList<Long>();var acceptedMicros=new ArrayList<Long>();
        for(var hit:hits) {
            outcomes.merge(hit.status()+":"+hit.code(),1,Integer::sum);allMicros.add(hit.nanos()/1000);
            if(hit.status()==202 && hit.id()!=null) {accepted++;acceptedMicros.add(hit.nanos()/1000);}
            else if(hit.status()==429 && Set.of("FLASH_SALE_BUSY","FLASH_SALE_QUEUE_FULL").contains(hit.code())) rejected++;
            else errors++;
        }
        var rows=jdbc.queryForList("SELECT id,buyer_id FROM purchase_attempt WHERE activity_id=?",sale.id());
        int pending=jdbc.queryForObject("SELECT COUNT(*) FROM purchase_attempt WHERE activity_id=? AND qualification_held=TRUE AND order_id IS NULL",Integer.class,sale.id());
        var owners=new HashMap<Long,Actor>();for(var actor:actors) owners.put(actor.id(),actor);
        int checkoutErrors=0;
        // Outside the burst measurement, persist shipping on each ORIGINAL durable intent; no replacement IDs/retries mask the burst.
        for(var row:rows) {
            var response=call(owners.get(((Number)row.get("buyer_id")).longValue()),HttpMethod.POST,
                    "/api/flash-sale-attempts/"+row.get("id")+"/checkout",Map.of("receiver","fixture","address","fixture"));
            if(response.getStatusCode().value()!=202) checkoutErrors++;
        }
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(90);int unresolved;
        do {
            unresolved=jdbc.queryForObject("""
                    SELECT COUNT(*) FROM purchase_attempt p LEFT JOIN trade_order o ON o.id=p.order_id
                    WHERE p.activity_id=? AND NOT(p.state='RELEASED' OR (p.state='ORDER_SUBMITTED' AND o.state='PENDING_PAYMENT'))
                    """,Integer.class,sale.id());
            if(unresolved>0) Thread.sleep(100);
        } while(unresolved>0 && System.nanoTime()<deadline);
        int confirmed=jdbc.queryForObject("""
                SELECT COUNT(*) FROM purchase_attempt p JOIN trade_order o ON o.id=p.order_id
                WHERE p.activity_id=? AND p.state='ORDER_SUBMITTED' AND o.state='PENDING_PAYMENT'
                """,Integer.class,sale.id());
        int released=count(sale,"state='RELEASED'");
        var result=new LinkedHashMap<String,Object>();result.put("callers",callers);result.put("activityId",sale.id());
        result.put("accepted",accepted);result.put("expectedRejected",rejected);result.put("httpErrors",errors);result.put("outcomes",outcomes);
        result.put("acceptedRate",accepted/(double)callers);result.put("confirmedOrderRateAllRequests",confirmed/(double)callers);
        result.put("confirmedOrderRateDurableAttempts",rows.isEmpty()?null:confirmed/(double)rows.size());
        result.put("ingressMs",ingressMs);result.put("observationMs",(System.nanoTime()-began)/1_000_000.0);
        Collections.sort(allMicros);Collections.sort(acceptedMicros);
        result.put("allP50Ms",percentile(allMicros,.50));result.put("allP95Ms",percentile(allMicros,.95));
        result.put("acceptedP95Ms",percentile(acceptedMicros,.95));result.put("latencyMicrosSorted",allMicros);
        result.put("acceptedLatencyMicrosSorted",acceptedMicros);
        result.put("durableAttempts",rows.size());result.put("pendingAfterIngress",pending);result.put("checkoutErrors",checkoutErrors);
        result.put("confirmedOrders",confirmed);result.put("released",released);result.put("unresolved",unresolved);
        result.put("allocated",jdbc.queryForObject("SELECT allocated_quantity FROM flash_sale_activity WHERE id=?",Integer.class,sale.id()));
        result.put("remoteReserved",FlashSaleRecoveryIT.inventory.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Integer.class,sale.sku()));
        result.put("remotePhysical",FlashSaleRecoveryIT.inventory.queryForObject("SELECT physical FROM inventory_stock WHERE sku_id=?",Integer.class,sale.sku()));
        result.put("reservationLines",FlashSaleRecoveryIT.inventory.queryForObject("SELECT COALESCE(SUM(quantity),0) FROM inventory_reservation_line WHERE sku_id=? AND state='RESERVED'",Integer.class,sale.sku()));
        result.put("inventoryReserveEvents",FlashSaleRecoveryIT.inventory.queryForObject("SELECT COUNT(*) FROM inventory_event WHERE sku_id=? AND kind='RESERVE'",Integer.class,sale.sku()));
        result.put("inventoryReservedDelta",FlashSaleRecoveryIT.inventory.queryForObject("SELECT COALESCE(SUM(after_reserved-before_reserved),0) FROM inventory_event WHERE sku_id=?",Integer.class,sale.sku()));
        result.put("inventoryCommandReceipts",FlashSaleRecoveryIT.inventory.queryForObject("""
                SELECT COUNT(*) FROM inventory_command c JOIN inventory_reservation_line l ON l.order_id=c.order_id
                WHERE l.sku_id=? AND c.outcome->>'$.eventType'='INVENTORY_RESERVED'
                """,Integer.class,sale.sku()));
        result.put("qualified",count(sale,"qualification_held=TRUE"));
        for(String table:new String[]{"flash_sale_order_outbox","flash_sale_order_inbox"}) result.put(table.endsWith("outbox")?"outbox":"inbox",
                jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" e JOIN purchase_attempt p ON p.id=e.attempt_id WHERE p.activity_id=?",Integer.class,sale.id()));
        result.put("entrySnapshot",policy.snapshot());return result;
    }

    @Test @Order(2) void backlogCountAndInsertAreAtomicAndSameBuyerRetryConsumesNoSlot() throws Exception {
        Actor admin=actor("ADMIN");Sale sale=sale(admin,4);var held=new ArrayList<Actor>();String original=null;
        for(int i=0;i<23;i++) {
            var actor=actor("BUYER");held.add(actor);var body=expect(call(actor,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),202);
            if(i==0) original=body.path("id").asText();
        }
        var newcomers=new ArrayList<Actor>();for(int i=0;i<20;i++) newcomers.add(actor("BUYER"));
        var ready=new CountDownLatch(20);var go=new CountDownLatch(1);int accepted=0;
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks=new ArrayList<Future<Hit>>();for(var actor:newcomers) tasks.add(pool.submit(()->{ready.countDown();go.await();return ingress(actor,sale.id());}));
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();go.countDown();
            for(var task:tasks) {var hit=task.get(20,TimeUnit.SECONDS);assertThat(hit.status()).isIn(202,429);if(hit.status()==202) accepted++;}
        }
        assertThat(accepted).isOne();assertThat(count(sale,"qualification_held=TRUE AND order_id IS NULL")).isEqualTo(24);
        assertThat(expect(call(held.getFirst(),HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),202).path("id").asText()).isEqualTo(original);
        var full=call(actor("BUYER"),HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null);
        assertThat(expect(full,429).path("code").asText()).isEqualTo("FLASH_SALE_QUEUE_FULL");assertThat(full.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        expect(call(held.getFirst(),HttpMethod.POST,"/api/flash-sale-attempts/"+original+"/checkout",Map.of("receiver","fixture","address","fixture")),202);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(count(sale,"qualification_held=TRUE AND order_id IS NULL")==24 && System.nanoTime()<end) Thread.sleep(100);
        expect(call(actor("BUYER"),HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),202);
        assertThat(count(sale,"qualification_held=TRUE AND order_id IS NULL")).isEqualTo(24);
        System.out.println("DAY41 BACKLOG initial=23 concurrentNew=20 inserted=1 cap=24 sameBuyerOriginal=true afterOneOrderNewSlot=true");
    }

    @Test @Order(3) void busyIsExplicitReadsAndAuthenticationRemainAvailableAndPermitsAreReturned() throws Exception {
        Actor admin=actor("ADMIN"),buyer=actor("BUYER"),disabled=actor("BUYER");Sale sale=sale(admin,4);int entered=0;
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?",disabled.id());
        try {
            while(policy.tryEnter()) entered++;
            assertThat(entered).isEqualTo(4);
            var busy=call(buyer,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null);
            assertThat(expect(busy,429).path("code").asText()).isEqualTo("FLASH_SALE_BUSY");assertThat(busy.getHeaders().getFirst("Retry-After")).isEqualTo("1");
            expect(call(null,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),401);
            expect(call(new Actor(buyer.id(),"not-a-jwt"),HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),401);
            expect(call(disabled,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),429);
            expect(call(buyer,HttpMethod.GET,"/api/flash-sales/"+sale.id(),null),200);
            assertThat(count(sale,"TRUE")).isZero();
        } finally {for(int i=0;i<entered;i++) policy.leave();}
        expect(call(buyer,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),202);
        expect(call(disabled,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),401);
        assertThat(policy.snapshot().active()).isZero();
        System.out.println("DAY41 GATE busy429BeforeMutation=true retryAfter=1 anonymousAndBadJwt401=true beforeAccountLookup=true disabled401WhenAvailable=true reads200=true permitsReturned=true");
    }

    @Test @Order(4) void databaseFailureRollsBackAndReturnsTheEntrancePermit() throws Exception {
        Actor admin=actor("ADMIN"),buyer=actor("BUYER");Sale sale=sale(admin,4);
        jdbc.execute("ALTER TABLE purchase_attempt ADD CONSTRAINT fixture_day41_insert CHECK(activity_id<>"+sale.id()+")");
        try {expect(call(buyer,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),503);assertThat(count(sale,"TRUE")).isZero();}
        finally {jdbc.execute("ALTER TABLE purchase_attempt DROP CHECK fixture_day41_insert");}
        assertThat(policy.snapshot().active()).isZero();
        expect(call(buyer,HttpMethod.POST,"/api/flash-sales/"+sale.id()+"/attempts",null),202);
        System.out.println("DAY41 DB_FAIL realConstraintFailure=true noIntentCommitted=true permitsReturned=true originalBuyerRetry=true");
    }

    private Hit ingress(Actor actor,long activity) {
        long start=System.nanoTime();
        try {
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/flash-sales/"+activity+"/attempts"))
                    .timeout(Duration.ofSeconds(12)).header("Authorization","Bearer "+actor.token()).POST(HttpRequest.BodyPublishers.noBody()).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());var body=json.readTree(response.body());
            return new Hit(response.statusCode(),response.statusCode()==202?body.path("state").asText():body.path("code").asText(),body.path("id").textValue(),System.nanoTime()-start);
        } catch(Exception failure) {
            if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
            var detail=new StringBuilder();Throwable cause=failure;
            for(int i=0;cause!=null && i<5;i++,cause=cause.getCause()) {
                if(i>0) detail.append(" -> ");detail.append(cause.getClass().getSimpleName());
                if(cause.getMessage()!=null) detail.append(':').append(cause.getMessage().replace(actor.token(),"[redacted]").replace('\n',' ').replace('\r',' '));
            }
            return new Hit(0,detail.substring(0,Math.min(400,detail.length())),null,System.nanoTime()-start);
        }
    }
    private int count(Sale sale,String predicate) {return jdbc.queryForObject("SELECT COUNT(*) FROM purchase_attempt WHERE activity_id=? AND ("+predicate+")",Integer.class,sale.id());}
    private static Double percentile(List<Long> values,double percentile) {return values.isEmpty()?null:values.get((int)Math.ceil(values.size()*percentile)-1)/1000.0;}
    private Actor actor(String role) {
        String login="day41"+UUID.randomUUID().toString().replace("-","");
        jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES (?,'fixture-not-a-login-password',?)",login,role);
        long id=jdbc.queryForObject("SELECT id FROM app_user WHERE login_name=?",Long.class,login);Instant now=Instant.now();
        var claims=JwtClaimsSet.builder().issuer("commerceflow-trade").audience(List.of("commerceflow-web"))
                .subject(Long.toString(id)).issuedAt(now).expiresAt(now.plusSeconds(300)).id(UUID.randomUUID().toString()).build();
        return new Actor(id,encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue());
    }
    private Sale sale(Actor admin,int quota) throws Exception {
        String code=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",code,admin.id(),admin.id());
        long product=jdbc.queryForObject("SELECT id FROM catalog_product WHERE title=?",Long.class,code);
        jdbc.update("INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,?,'fixture',2000,?,?)",product,code,admin.id(),admin.id());
        long sku=jdbc.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?",Long.class,code);
        FlashSaleRecoveryIT.inventory.update("INSERT INTO inventory_stock(sku_id,physical) VALUES (?,?)",sku,quota);
        long activity=Long.parseLong(expect(call(admin,HttpMethod.POST,"/api/admin/flash-sales",Map.of("title","fixture","skuId",Long.toString(sku),
                "salePriceCents","1200","totalQuantity",quota,"startsAt",Instant.now().minusSeconds(60).toString(),"endsAt",Instant.now().plusSeconds(3600).toString())),201).path("id").asText());
        expect(call(admin,HttpMethod.POST,"/api/admin/flash-sales/"+activity+"/admission-initialization",null),200);return new Sale(activity,sku,quota);
    }
    private ResponseEntity<String> call(Actor actor,HttpMethod method,String path,Object body) {
        var headers=new HttpHeaders();headers.setContentType(MediaType.APPLICATION_JSON);if(actor!=null) headers.setBearerAuth(actor.token());
        return http.exchange(path,method,new HttpEntity<>(body,headers),String.class);
    }
    private JsonNode expect(ResponseEntity<String> response,int status) throws Exception {
        var body=json.readTree(response.getBody());assertThat(response.getStatusCode().value()).as("HTTP %s",body.path("code").asText()).isEqualTo(status);return body;
    }
}
