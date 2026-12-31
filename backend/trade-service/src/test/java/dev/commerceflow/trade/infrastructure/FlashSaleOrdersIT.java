package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.commerceflow.trade.flashsale.*;
import dev.commerceflow.trade.inventory.InventoryReservationRelay;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpEntity;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "management.server.port=0","commerceflow.observability.snapshot-delay-ms=600000",
        "commerceflow.inventory.pilot-enabled=true","commerceflow.inventory.delay-ms=600000",
        "commerceflow.inventory.expiry-delay-ms=600000","commerceflow.flash-sale.delay-ms=600000"})
@ActiveProfiles({"database","inventory-saga","flash-sale-admission","flash-sale-orders","observability"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
class FlashSaleOrdersIT {
    private static final String PASSWORD="fixture-password-123", TOKEN=token(), REDIS_PASSWORD=UUID.randomUUID().toString();
    private static String token() {
        byte[] value=new byte[32]; new java.security.SecureRandom().nextBytes(value); return HexFormat.of().formatHex(value);
    }
    @Container static final MySQLContainer<?> INVENTORY=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql"))
            .withDatabaseName("flash_inventory").withUsername("flash_inventory_test").withPassword(UUID.randomUUID().toString());
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>(TestImages.locked("REDIS_IMAGE","redis"))
            .withExposedPorts(6379).withCommand("redis-server","--requirepass",REDIS_PASSWORD);
    private static Process inventoryProcess;
    @org.springframework.boot.test.web.server.LocalManagementPort int managementPort;
    @Autowired io.micrometer.core.instrument.MeterRegistry registry;
    @Autowired dev.commerceflow.trade.observability.TradeMetrics metrics;
    private static HttpServer bridge;
    private static final AtomicBoolean DROP_REPLY=new AtomicBoolean();
    private static JdbcTemplate inventory;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry props) throws Exception {
        OutboxRelayIT.start(); // Isolated real MySQL + one-queue Broker fixture, owned by this class.
        var mysql=OutboxRelayIT.db.mysql;
        props.add("spring.datasource.url",mysql::getJdbcUrl); props.add("spring.datasource.username",mysql::getUsername);
        props.add("spring.datasource.password",mysql::getPassword);
        byte[] secret=new byte[64]; new java.security.SecureRandom().nextBytes(secret);
        props.add("commerceflow.jwt-secret-base64",()->Base64.getEncoder().encodeToString(secret));
        props.add("commerceflow.admission.host",REDIS::getHost); props.add("commerceflow.admission.port",()->REDIS.getMappedPort(6379));
        props.add("commerceflow.admission.password",()->REDIS_PASSWORD);
        props.add("commerceflow.flash-sale.nameserver",()->OutboxRelayIT.address);
        props.add("commerceflow.flash-sale.topic",()->OutboxRelayIT.TOPIC);
        props.add("commerceflow.flash-sale.producer-group",()->"Day38Publisher");
        props.add("commerceflow.flash-sale.consumer-group",()->OutboxRelayIT.GROUP);
        props.add("commerceflow.flash-sale.broker",()->"day23-broker"); props.add("commerceflow.flash-sale.queue-id",()->0);
        Path module=TestImages.repositoryRoot().resolve("backend/inventory-service");
        Flyway.configure().dataSource(INVENTORY.getJdbcUrl(),INVENTORY.getUsername(),INVENTORY.getPassword())
                .locations("filesystem:"+module.resolve("src/main/resources/db/inventory")).cleanDisabled(true).load().migrate();
        inventory=new JdbcTemplate(new DriverManagerDataSource(INVENTORY.getJdbcUrl(),INVENTORY.getUsername(),INVENTORY.getPassword()));
        Path log=module.resolve("target/day38-inventory-it.log");
        String executable=System.getProperty("os.name").startsWith("Windows")?"java.exe":"java";
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin",executable).toString(),"-jar",
                module.resolve("target/inventory-service-0.1.0-SNAPSHOT.jar").toString(),"--server.port=0","--spring.profiles.active=observability","--management.server.port=0")
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("INVENTORY_DB_URL",INVENTORY.getJdbcUrl());
        builder.environment().put("INVENTORY_DB_USER",INVENTORY.getUsername());
        builder.environment().put("INVENTORY_DB_PASSWORD",INVENTORY.getPassword());
        builder.environment().put("INVENTORY_COMMAND_TOKEN",TOKEN);
        inventoryProcess=builder.start();
        int port=0; long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(40);
        while(inventoryProcess.isAlive() && System.nanoTime()<end) {
            var match=Pattern.compile("Tomcat started on port (\\d+)").matcher(Files.readString(log));
            if(match.find()) { port=Integer.parseInt(match.group(1)); break; } Thread.sleep(100);
        }
        if(port==0) throw new IllegalStateException("Inventory startup failed; see target/day38-inventory-it.log");
        final int actualPort=port;
        var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        bridge=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        bridge.createContext("/",exchange->{
            try(exchange) {
                String path=exchange.getRequestURI().getRawPath();
                var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+actualPort+path)).timeout(Duration.ofSeconds(5))
                        .header("Authorization",exchange.getRequestHeaders().getFirst("Authorization"));
                String trace=exchange.getRequestHeaders().getFirst("X-Trace-Id");
                if(trace!=null) request.header("X-Trace-Id",trace);
                boolean post="POST".equals(exchange.getRequestMethod());
                if(post) request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
                var response=client.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
                if(post && path.endsWith("/reserve") && response.statusCode()==200 && DROP_REPLY.compareAndSet(true,false)) return;
                exchange.sendResponseHeaders(response.statusCode(),response.body().length); exchange.getResponseBody().write(response.body());
            } catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        bridge.start();
        props.add("commerceflow.inventory.origin",()->"http://127.0.0.1:"+bridge.getAddress().getPort());
        props.add("commerceflow.inventory.command-token",()->TOKEN);
    }

    @AfterAll static void close() throws Exception {
        if(bridge!=null) bridge.stop(0);
        if(inventoryProcess!=null) { inventoryProcess.destroy(); if(!inventoryProcess.waitFor(8,TimeUnit.SECONDS)) inventoryProcess.destroyForcibly(); }
        OutboxRelayIT.stop();
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired FlashSaleOrderWorker worker;
    @Autowired FlashSaleOrderInbox inbox;
    @Autowired InventoryReservationRelay relay;
    private User admin,buyer,other;
    private long sku;
    record User(long id,String token) {}
    @BeforeEach void fixture() throws Exception {
        admin=user("ADMIN"); buyer=user("BUYER"); other=user("BUYER");
        String code=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",code,admin.id(),admin.id());
        long product=jdbc.queryForObject("SELECT id FROM catalog_product WHERE title=?",Long.class,code);
        jdbc.update("INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,?,'fixture',2000,?,?)",product,code,admin.id(),admin.id());
        sku=jdbc.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?",Long.class,code);
        inventory.update("INSERT INTO inventory_stock(sku_id,physical) VALUES (?,5)",sku);
    }

    @Test void queuedRequestCreatesOneOrderFromRealRepeatedMessagesAtTheActivityPrice() throws Exception {
        String activity=activity(1), attempt=admitted(buyer,activity);
        var queued=expect(submit(buyer,attempt,shipping()),202);
        assertThat(queued.path("state").asText()).isEqualTo("QUEUED");
        assertThat(orderCount(buyer)).isZero();
        var event=event(attempt);
        assertThat(expect(submit(buyer,attempt,shipping()),202)).isEqualTo(queued);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_order_outbox WHERE attempt_id=?",Integer.class,attempt)).isOne();
        awaitProcessed(attempt);
        assertThat(result(buyer,attempt).path("state").asText()).isEqualTo("WAITING_INVENTORY");
        OutboxRelayIT.transport.send((String)event.get("event_id"),((String)event.get("payload")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(20); int consumed=0;
        while(consumed==0 && System.nanoTime()<end) consumed+=worker.runOnce();
        assertThat(consumed).isPositive();
        settleInventory();
        var complete=result(buyer,attempt);
        assertThat(complete.path("state").asText()).isEqualTo("ORDER_CREATED");
        assertThat(complete.path("orderState").asText()).isEqualTo("PENDING_PAYMENT");
        assertThat(orderCount(buyer)).isOne();
        assertThat(jdbc.queryForObject("SELECT subtotal_cents FROM price_snapshot WHERE order_id=?",Long.class,complete.path("orderId").asText())).isEqualTo(1200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_order_inbox WHERE attempt_id=?",Integer.class,attempt)).isOne();
        assertThat(stock()).isOne();
        System.out.println("DAY38 MQ repeatedRealMessages=true queuedBeforeOrder=true sqlOrders=1 inbox=1 activityPrice=1200 remoteReserved=1 final=PENDING_PAYMENT");
    }

    @Test void databaseQuotaRejectsAnExtraAdmittedIntentWithoutCreatingAnotherOrder() throws Exception {
        String activity=activity(2), first=admitted(buyer,activity), second=admitted(other,activity);
        expect(submit(buyer,first,shipping()),202); expect(submit(other,second,shipping()),202);
        // Failure fixture creates Redis/SQL quota disagreement after queueing, before any consumption.
        jdbc.update("UPDATE flash_sale_activity SET total_quantity=1 WHERE id=?",activity);
        awaitProcessed(first); awaitProcessed(second); settleInventory();
        var states=List.of(result(buyer,first).path("state").asText(),result(other,second).path("state").asText());
        assertThat(states).containsExactlyInAnyOrder("ORDER_CREATED","REJECTED");
        assertThat(orderCount(buyer)+orderCount(other)).isOne();
        assertThat(jdbc.queryForObject("SELECT allocated_quantity FROM flash_sale_activity WHERE id=?",Integer.class,activity)).isOne();
        assertThat(stock()).isOne();
        System.out.println("DAY38 QUOTA redisAdmitted=2 databaseQuota=1 sqlOrders=1 rejected=1 allocated=1 remoteReserved=1");
    }

    @Test void actualInventoryShortageNeverBecomesAnOrderReadyForPayment() throws Exception {
        String activity=activity(2), first=admitted(buyer,activity), second=admitted(other,activity);
        inventory.update("UPDATE inventory_stock SET physical=1 WHERE sku_id=?",sku);
        expect(submit(buyer,first,shipping()),202); expect(submit(other,second,shipping()),202);
        awaitProcessed(first); awaitProcessed(second); settleInventory();
        var states=List.of(result(buyer,first).path("state").asText(),result(other,second).path("state").asText());
        assertThat(states).containsExactlyInAnyOrder("ORDER_CREATED","ORDER_FAILED");
        assertThat(stock()).isOne();
        assertThat(inventory.queryForObject("SELECT COUNT(*) FROM inventory_reservation_line WHERE sku_id=? AND state='RESERVED'",Integer.class,sku)).isOne();
        assertThat(jdbc.queryForObject("SELECT allocated_quantity FROM flash_sale_activity WHERE id=?",Integer.class,activity)).isEqualTo(2);
        System.out.println("DAY38 STOCK sqlOrders=2 physical=1 reserved=1 payableOrders=1 failedOrders=1 quotaHeldConservatively=2");
    }

    @Test void attemptAndOutboxRollBackTogetherAndRetryKeepsTheOriginalNumber() throws Exception {
        String activity=activity(1), attempt=admitted(buyer,activity);
        jdbc.execute("ALTER TABLE flash_sale_order_outbox ADD CONSTRAINT fixture_day38_outbox CHECK(attempt_id<>'"+attempt+"')");
        try { expect(submit(buyer,attempt,shipping()),503); }
        finally { jdbc.execute("ALTER TABLE flash_sale_order_outbox DROP CHECK fixture_day38_outbox"); }
        assertThat(result(buyer,attempt).path("state").asText()).isEqualTo("PENDING_ADMISSION");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_order_outbox WHERE attempt_id=?",Integer.class,attempt)).isZero();
        expect(submit(buyer,attempt,shipping()),202); awaitProcessed(attempt); settleInventory();
        assertThat(orderCount(buyer)).isOne();
        System.out.println("DAY38 HANDOFF insertFailureRolledBackStateAndOutbox=true originalAttemptRetried=true sqlOrders=1");
    }

    @Test void consumerRollbackRewindsTheRealQueueAndDoesNotLeaveAnOrderOrQuota() throws Exception {
        String activity=activity(1), attempt=admitted(buyer,activity);
        expect(submit(buyer,attempt,shipping()),202);
        long fence=jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM trade_order",Long.class);
        jdbc.execute("ALTER TABLE inventory_saga_outbox ADD CONSTRAINT fixture_day38_command CHECK(order_id<="+fence+")");
        boolean failed=false; long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(25);
        try {
            while(!failed && System.nanoTime()<end) {
                try { worker.runOnce(); } catch(org.springframework.dao.DataAccessException expected) { failed=true; }
            }
            assertThat(failed).isTrue();
            assertThat(orderCount(buyer)).isZero();
            assertThat(jdbc.queryForObject("SELECT allocated_quantity FROM flash_sale_activity WHERE id=?",Integer.class,activity)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_order_inbox WHERE attempt_id=?",Integer.class,attempt)).isZero();
        } finally { jdbc.execute("ALTER TABLE inventory_saga_outbox DROP CHECK fixture_day38_command"); }
        awaitProcessed(attempt); settleInventory();
        assertThat(orderCount(buyer)).isOne();
        System.out.println("DAY38 CONSUMER rollbackOrdersQuotaInbox=true realQueueRewound=true retryOrders=1");
    }

    @Test void lostRemoteInventoryReplyStaysPendingUntilTheOriginalCommandIsConfirmed() throws Exception {
        String activity=activity(1), attempt=admitted(buyer,activity);
        expect(submit(buyer,attempt,shipping()),202); awaitProcessed(attempt);
        DROP_REPLY.set(true); relay.dispatchOne();
        assertThat(DROP_REPLY.get()).isFalse();
        assertThat(result(buyer,attempt).path("state").asText()).isEqualTo("WAITING_INVENTORY");
        assertThat(stock()).isOne();
        String command=jdbc.queryForObject("SELECT command_id FROM inventory_saga_outbox WHERE order_id=(SELECT order_id FROM purchase_attempt WHERE id=?)",String.class,attempt);
        settleInventory();
        assertThat(result(buyer,attempt).path("state").asText()).isEqualTo("ORDER_CREATED");
        assertThat(inventory.queryForObject("SELECT COUNT(*) FROM inventory_command WHERE command_id=?",Integer.class,command)).isOne();
        assertThat(stock()).isOne();
        System.out.println("DAY38 UNKNOWN remoteCommittedReplyLost=true waitingBeforeConfirmation=true sameCommandConfirmed=true stockEffects=1");
    }

    @Test void authorizationImmutableShippingEpochAndRegisteredEventProtectTheResult() throws Exception {
        String activity=activity(1);
        String attempt=expect(call(buyer,HttpMethod.POST,"/api/flash-sales/"+activity+"/attempts",null),202).path("id").asText();
        expect(submit(buyer,attempt,shipping()),409);
        expect(call(buyer,HttpMethod.POST,"/api/flash-sale-attempts/"+attempt+"/admission",null),202);
        expect(submit(other,attempt,shipping()),404); expect(submit(admin,attempt,shipping()),403); expect(submit(null,attempt,shipping()),401);
        expect(submit(buyer,attempt,Map.of("receiver",123,"address","fixture")),400);
        expect(submit(buyer,attempt,Map.of("receiver"," ","address","fixture")),400);
        expect(submit(buyer,attempt,shipping()),202);
        expect(submit(buyer,attempt,Map.of("receiver","changed","address","fixture")),409);
        expect(call(other,HttpMethod.GET,"/api/flash-sale-attempts/"+attempt+"/result",null),404);
        var e=event(attempt); String key=(String)e.get("event_id");
        var changed=json.readTree((String)e.get("payload")); ((com.fasterxml.jackson.databind.node.ObjectNode)changed).put("epoch",UUID.randomUUID().toString());
        assertThatThrownBy(()->inbox.accept(key,json.writeValueAsBytes(changed))).isInstanceOf(IllegalArgumentException.class);
        jdbc.update("UPDATE flash_sale_activity SET epoch=? WHERE id=?",UUID.randomUUID().toString(),activity);
        awaitProcessed(attempt);
        assertThat(result(buyer,attempt).path("state").asText()).isEqualTo("REJECTED");
        assertThat(result(buyer,attempt).path("failureCode").asText()).isEqualTo("FLASH_SALE_EPOCH_CHANGED");
        assertThat(orderCount(buyer)).isZero();
        System.out.println("DAY38 GUARDS ownerOnly=true shippingImmutable=true changedEnvelopeRejected=true oldEpochRejected=true");
    }


    @Test void failedOrderHasOneSafeTraceAcrossMqAndInventoryAndScrapesWithoutIdentityLabels() throws Exception {
        String sale=activity(1), attempt=admitted(buyer,sale);
        inventory.update("UPDATE inventory_stock SET physical=0 WHERE sku_id=?",sku);
        var response=submit(buyer,attempt,shipping());expect(response,202);
        String trace=response.getHeaders().getFirst("X-Trace-Id");
        assertThat(UUID.fromString(trace).toString()).isEqualTo(trace);
        assertThat(json.readTree((String)event(attempt).get("payload")).path("traceId").asText()).isEqualTo(trace);
        var capture=new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
                event.prepareForDeferredProcessing();super.append(event);
            }
        };capture.start();
        var consumerLogger=(ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(FlashSaleOrderInbox.class);
        var relayLogger=(ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(InventoryReservationRelay.class);
        consumerLogger.addAppender(capture);relayLogger.addAppender(capture);
        try { awaitProcessed(attempt);settleInventory(); }
        finally { consumerLogger.detachAppender(capture);relayLogger.detachAppender(capture);capture.stop(); }
        assertThat(capture.list.stream().filter(e->trace.equals(e.getMDCPropertyMap().get("traceId")))
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList())
                .anyMatch(m->m.contains("phase=flash_sale_consume"))
                .anyMatch(m->m.contains("phase=inventory_dispatch"));
        long order=jdbc.queryForObject("SELECT order_id FROM purchase_attempt WHERE id=?",Long.class,attempt);
        assertThat(result(buyer,attempt).path("orderState").asText()).isEqualTo("RESERVATION_FAILED");
        var saved=jdbc.queryForMap("SELECT trace_id,result FROM inventory_saga_outbox WHERE order_id=?",order);
        assertThat(saved.get("trace_id")).isEqualTo(trace);
        assertThat(json.readTree((String)saved.get("result")).path("traceId").asText()).isEqualTo(trace);
        Path inventoryLog=TestImages.repositoryRoot().resolve("backend/inventory-service/target/day38-inventory-it.log");
        assertThat(Files.readString(inventoryLog)).contains("trace="+trace,
                "phase=inventory_http");
        metrics.refresh();
        assertThat(registry.get("commerceflow.snapshot.available").gauge().value()).isEqualTo(1);
        String scrape=http.getForObject("http://127.0.0.1:"+managementPort+"/actuator/prometheus",String.class);
        assertThat(scrape.contains(TOKEN)||scrape.contains(PASSWORD)).as("scrape must not contain fixture credentials").isFalse();
        assertThat(scrape).contains("jvm_memory_used_bytes", "hikaricp_connections", "commerceflow_orders", "commerceflow_backlog");
        assertThat(scrape).doesNotContain(trace,attempt);
        Files.writeString(TestImages.repositoryRoot().resolve("backend/trade-service/target/day43-metrics.prom"),scrape);
        assertThat(http.getForEntity("/actuator/prometheus",String.class).getStatusCode().value()).isEqualTo(404);
        assertThat(http.getForEntity("http://127.0.0.1:"+managementPort+"/actuator/env",String.class).getStatusCode().value()).isEqualTo(404);
        registry.counter("fixture.identity","orderId",Long.toString(order)).increment();
        assertThat(registry.find("fixture.identity").meters()).isEmpty();
        for(var meter:registry.getMeters()) for(var tag:meter.getId().getTags())
            assertThat(tag.getKey().replace("_", "").toLowerCase()).isNotIn("orderid","userid","traceid","attemptid","eventid","commandid");
        jdbc.execute("RENAME TABLE notification_failure TO fixture_metrics_failure");
        try {
            metrics.refresh();
            assertThat(registry.get("commerceflow.snapshot.available").gauge().value()).isZero();
            assertThat(registry.get("commerceflow.backlog").tag("queue","notification_dead").gauge().value()).isNaN();
            String unavailable=http.getForObject("http://127.0.0.1:"+managementPort+"/actuator/prometheus",String.class);
            assertThat(unavailable.lines().filter(line->line.startsWith("commerceflow_backlog{") && line.contains("notification_dead")))
                    .allMatch(line->line.endsWith(" NaN"));
        } finally { jdbc.execute("RENAME TABLE fixture_metrics_failure TO notification_failure");metrics.refresh(); }
        assertThat(registry.get("commerceflow.snapshot.available").gauge().value()).isEqualTo(1);
        MonitoringProbe.verify(managementPort,inventoryLog,json);
        assertThat(org.slf4j.MDC.get("traceId")).isNull();
        System.out.println("DAY43 TRACE trace="+trace+" realMq=true failedOrder=RESERVATION_FAILED inventoryReceiptSameTrace=true diagnosticMain404=true labelsBounded=true snapshotFailureNaN=true");
    }

    private String activity(int total) throws Exception {
        String id=expect(call(admin,HttpMethod.POST,"/api/admin/flash-sales",Map.of("title","fixture","skuId",Long.toString(sku),"salePriceCents","1200",
                "totalQuantity",total,"startsAt",Instant.now().minusSeconds(60).toString(),"endsAt",Instant.now().plusSeconds(3600).toString())),201).path("id").asText();
        expect(call(admin,HttpMethod.POST,"/api/admin/flash-sales/"+id+"/admission-initialization",null),200); return id;
    }
    private String admitted(User user,String activity) throws Exception {
        String id=expect(call(user,HttpMethod.POST,"/api/flash-sales/"+activity+"/attempts",null),202).path("id").asText();
        assertThat(expect(call(user,HttpMethod.POST,"/api/flash-sale-attempts/"+id+"/admission",null),202).path("decision").asText()).isEqualTo("ADMITTED"); return id;
    }
    private Map<String,String> shipping() { return Map.of("receiver","fixture","address","fixture"); }
    private ResponseEntity<String> submit(User user,String attempt,Object body) { return call(user,HttpMethod.POST,"/api/flash-sale-attempts/"+attempt+"/orders",body); }
    private JsonNode result(User user,String attempt) throws Exception { return expect(call(user,HttpMethod.GET,"/api/flash-sale-attempts/"+attempt+"/result",null),200); }
    private Map<String,Object> event(String attempt) { return jdbc.queryForMap("SELECT * FROM flash_sale_order_outbox WHERE attempt_id=?",attempt); }
    private long stock() { return inventory.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,sku); }
    private long orderCount(User user) { return jdbc.queryForObject("SELECT COUNT(*) FROM trade_order WHERE buyer_id=?",Long.class,user.id()); }
    private void awaitProcessed(String attempt) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(System.nanoTime()<end) {
            worker.runOnce();
            if(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_order_inbox WHERE attempt_id=?",Integer.class,attempt)==1) return;
            Thread.sleep(50);
        }
        fail("Real Broker did not complete the attempt");
    }
    private void settleInventory() {
        for(int i=0;i<20 && jdbc.queryForObject("SELECT COUNT(*) FROM inventory_saga_outbox WHERE status='PENDING'",Integer.class)>0;i++) {
            jdbc.update("UPDATE inventory_saga_outbox SET next_attempt_at=NOW(6) WHERE status='PENDING'"); relay.dispatchOne();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_saga_outbox WHERE status='PENDING'",Integer.class)).isZero();
    }
    private ResponseEntity<String> call(User user,HttpMethod method,String path,Object body) {
        var headers=new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON); if(user!=null) headers.setBearerAuth(user.token());
        return http.exchange(path,method,new HttpEntity<>(body,headers),String.class);
    }
    private JsonNode expect(ResponseEntity<String> response,int status) throws Exception {
        var value=json.readTree(response.getBody()); assertThat(response.getStatusCode().value()).as("HTTP %s",value.path("code").asText()).isEqualTo(status); return value;
    }
    private User user(String role) throws Exception {
        String name="day38"+UUID.randomUUID().toString().replace("-","");
        jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES (?,?,?)",name,passwords.encode(PASSWORD),role);
        long id=jdbc.queryForObject("SELECT id FROM app_user WHERE login_name=?",Long.class,name);
        return new User(id,expect(http.postForEntity("/api/auth/login",Map.of("loginName",name,"password",PASSWORD),String.class),200).path("accessToken").asText());
    }
}
