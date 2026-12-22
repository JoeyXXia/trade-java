package dev.commerceflow.trade.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.commerceflow.trade.inventory.InventoryReservationRelay;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "commerceflow.inventory.pilot-enabled=true", "commerceflow.inventory.delay-ms=600000",
        "commerceflow.inventory.expiry-delay-ms=600000",
        "commerceflow.payment.closure-sweep-ms=600000", "commerceflow.payment.refund-sweep-ms=600000"
})
@ActiveProfiles({"database", "inventory-saga", "payments"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class InventoryReservationSagaIT {
    @Container
    static final MySQLContainer<?> TRADE = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("saga_trade").withUsername("saga_trade_app").withPassword(randomHex());
    @Container
    static final MySQLContainer<?> INVENTORY = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("saga_inventory").withUsername("saga_inventory_app").withPassword(randomHex());
    @Container
    static final MySQLContainer<?> PROVIDER = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("saga_provider").withUsername("saga_provider_app").withPassword(randomHex());
    private static final String TOKEN = randomHex();
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final AtomicBoolean LOSE_RESERVE_RESPONSE = new AtomicBoolean();
    private static final AtomicBoolean FAIL_NEXT_LOOKUP = new AtomicBoolean();
    private static final AtomicInteger RESERVE_POSTS = new AtomicInteger();
    private static final AtomicInteger COMMAND_GETS = new AtomicInteger();
    private static Process inventoryProcess;
    private static Process providerProcess;
    private static HttpServer bridge;

    @Autowired JdbcTemplate trade;
    @Autowired ObjectMapper json;
    @Autowired TestRestTemplate http;
    @Autowired InventoryReservationRelay relay;
    @Autowired dev.commerceflow.trade.payments.ClosureSweep closureSweep;
    @Autowired dev.commerceflow.trade.payments.OrderClosure closure;
    @Autowired dev.commerceflow.trade.payments.PaymentStore payments;
    @Autowired dev.commerceflow.trade.payments.ProviderClient provider;
    private User admin;
    private User buyer;
    private long sku;

    @DynamicPropertySource
    static void register(DynamicPropertyRegistry properties) throws Exception {
        Flyway.configure().dataSource(TRADE.getJdbcUrl(), TRADE.getUsername(), TRADE.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        Path module = TestImages.repositoryRoot().resolve("backend/inventory-service");
        Flyway.configure().dataSource(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword())
                .locations("filesystem:" + module.resolve("src/main/resources/db/inventory"))
                .cleanDisabled(true).load().migrate();
        Path providerModule = TestImages.repositoryRoot().resolve("backend/payment-simulator");
        Flyway.configure().dataSource(PROVIDER.getJdbcUrl(), PROVIDER.getUsername(), PROVIDER.getPassword())
                .locations("filesystem:" + providerModule.resolve("src/main/resources/db/provider"))
                .cleanDisabled(true).load().migrate();
        var key = new byte[64];
        new SecureRandom().nextBytes(key);
        String signingKey = Base64.getEncoder().encodeToString(key);
        try {
            int port = startInventory(module);
            bridge = startBridge(port);
            int paymentPort = startProvider(providerModule, signingKey);
            properties.add("commerceflow.payment.provider-url", () -> "http://127.0.0.1:" + paymentPort);
            properties.add("commerceflow.payment.signing-key-base64", () -> signingKey);
        } catch (Exception failure) {
            stop();
            throw failure;
        }
        properties.add("spring.datasource.url", TRADE::getJdbcUrl);
        properties.add("spring.datasource.username", TRADE::getUsername);
        properties.add("spring.datasource.password", TRADE::getPassword);
        properties.add("commerceflow.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(key));
        properties.add("commerceflow.inventory.origin", () -> "http://127.0.0.1:" + bridge.getAddress().getPort());
        properties.add("commerceflow.inventory.command-token", () -> TOKEN);
    }

    private static int startInventory(Path module) throws Exception {
        Path jar = module.resolve("target/inventory-service-0.1.0-SNAPSHOT.jar");
        Path log = module.resolve("target/inventory-saga-trade-it.log");
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("Build the inventory module in the same reactor before the Trade Saga IT");
        }
        String java = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", java).toString(),
                "-jar", jar.toString(), "--server.port=0").redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("INVENTORY_DB_URL", INVENTORY.getJdbcUrl());
        builder.environment().put("INVENTORY_DB_USER", INVENTORY.getUsername());
        builder.environment().put("INVENTORY_DB_PASSWORD", INVENTORY.getPassword());
        builder.environment().put("INVENTORY_COMMAND_TOKEN", TOKEN);
        inventoryProcess = builder.start();
        return awaitPort(inventoryProcess, log);
    }

    private static int startProvider(Path module, String signingKey) throws Exception {
        Path jar = module.resolve("target/payment-simulator-0.1.0-SNAPSHOT.jar");
        Path log = module.resolve("target/provider-inventory-saga-it.log");
        String java = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", java).toString(),
                "-jar", jar.toString(), "--spring.profiles.active=provider", "--server.port=0")
                .redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("PROVIDER_DB_URL", PROVIDER.getJdbcUrl());
        builder.environment().put("PROVIDER_DB_USER", PROVIDER.getUsername());
        builder.environment().put("PROVIDER_DB_PASSWORD", PROVIDER.getPassword());
        builder.environment().put("PROVIDER_SIGNING_KEY_BASE64", signingKey);
        providerProcess = builder.start();
        return awaitPort(providerProcess, log);
    }

    private static int awaitPort(Process process, Path log) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        var portText = Pattern.compile("Tomcat started on port (\\d+)");
        while (process.isAlive() && System.nanoTime() < end) {
            var match = portText.matcher(Files.readString(log));
            if (match.find()) {
                return Integer.parseInt(match.group(1));
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Service JAR failed to start; see " + log);
    }

    private static HttpServer startBridge(int targetPort) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getRawPath();
                boolean reserve = "POST".equals(exchange.getRequestMethod()) && path.endsWith("/reserve");
                if (reserve) {
                    RESERVE_POSTS.incrementAndGet();
                }
                if ("GET".equals(exchange.getRequestMethod())) {
                    COMMAND_GETS.incrementAndGet();
                    if (FAIL_NEXT_LOOKUP.compareAndSet(true, false)) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                }
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + targetPort + path))
                        .timeout(Duration.ofSeconds(5))
                        .header("Authorization", exchange.getRequestHeaders().getFirst("Authorization"));
                if ("POST".equals(exchange.getRequestMethod())) {
                    request.header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
                }
                var response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (reserve && response.statusCode() == 200 && LOSE_RESERVE_RESPONSE.compareAndSet(true, false)) {
                    return;
                }
                exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                exchange.getResponseBody().write(response.body());
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        return server;
    }

    @AfterAll
    static void stop() throws InterruptedException {
        if (bridge != null) {
            bridge.stop(0);
        }
        stopProcess(inventoryProcess);
        stopProcess(providerProcess);
    }

    private static void stopProcess(Process process) throws InterruptedException {
        if (process != null) {
            process.destroy();
            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(8, TimeUnit.SECONDS);
            }
        }
    }

    @BeforeEach
    void setup() throws Exception {
        admin = user("ADMIN");
        buyer = user("BUYER");
        String code = UUID.randomUUID().toString();
        trade.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",
                code, admin.id(), admin.id());
        long product = trade.queryForObject("SELECT id FROM catalog_product WHERE title=?", Long.class, code);
        trade.update("""
                INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,?,'fixture',2000,?,?)
                """, product, code, admin.id(), admin.id());
        sku = trade.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?", Long.class, code);
        try (var connection = DriverManager.getConnection(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword());
             var insert = connection.prepareStatement("INSERT INTO inventory_stock(sku_id,physical) VALUES (?,5)")) {
            insert.setLong(1, sku);
            insert.executeUpdate();
        }
    }

    @Test
    void remoteCommitWithDroppedResponseRecoversByQueryThenCancelReleasesBoth() throws Exception {
        long coupon = claim();
        String key = UUID.randomUUID().toString();
        long order = created(coupon, 2, key);
        String adminPath = "/api/admin/orders/" + order + "/reconciliation";
        assertThat(expect(call(admin, HttpMethod.GET, adminPath, null, null), 200).path("inventory").path("state").asText())
                .isEqualTo("ABSENT");
        int posts = RESERVE_POSTS.get();
        int gets = COMMAND_GETS.get();
        LOSE_RESERVE_RESPONSE.set(true);
        try {
            relay.dispatchOne();
        } finally {
            LOSE_RESERVE_RESPONSE.set(false);
        }
        assertThat(state(order)).isEqualTo("RESERVING");
        assertThat(stock()).isEqualTo(2);
        assertThat(text("SELECT last_error FROM inventory_saga_outbox WHERE order_id=? AND kind='RESERVE'", order))
                .isEqualTo("INVENTORY_RESPONSE_UNKNOWN");
        String id = text("SELECT command_id FROM inventory_saga_outbox WHERE order_id=?", order);
        String retryPath = adminPath + "/commands/" + id + "/retry";
        expect(call(buyer, HttpMethod.GET, adminPath, null, null), 403);
        expect(call(null, HttpMethod.GET, adminPath, null, null), 401);
        expect(call(buyer, HttpMethod.POST, retryPath, null, null), 403);
        FAIL_NEXT_LOOKUP.set(true);
        try {
            var unavailable = expect(call(admin, HttpMethod.GET, adminPath, null, null), 200);
            assertThat(unavailable.path("inventory").path("state").asText()).isEqualTo("UNAVAILABLE");
            assertThat(unavailable.path("orderState").asText()).isEqualTo("RESERVING");
        } finally {
            FAIL_NEXT_LOOKUP.set(false);
        }
        var report = expect(call(admin, HttpMethod.GET, adminPath, null, null), 200);
        assertThat(report.path("orderState").asText()).isEqualTo("RESERVING");
        assertThat(report.path("observedCommandId").asText()).isEqualTo(id);
        assertThat(report.path("inventory").path("state").asText()).isEqualTo("ACCEPTED");
        assertThat(report.path("tradePayment").asText()).isEqualTo("NONE");
        assertThat(report.path("provider").path("state").asText()).isEqualTo("NOT_QUERIED");
        assertThat(report.path("commands").get(0).path("attempts").asInt()).isOne();
        trade.update("""
                UPDATE inventory_saga_outbox SET lease_token=?,lease_until=TIMESTAMPADD(MINUTE,2,CURRENT_TIMESTAMP(6)),
                    next_attempt_at=TIMESTAMPADD(MINUTE,3,CURRENT_TIMESTAMP(6)) WHERE command_id=?
                """, UUID.randomUUID().toString(), id);
        expect(call(admin, HttpMethod.POST, retryPath, null, null), 409);
        trade.update("UPDATE inventory_saga_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE command_id=?", id);
        assertThat(expect(call(admin, HttpMethod.POST, retryPath, null, null), 202).path("state").asText()).isEqualTo("SCHEDULED");
        assertThat(expect(call(admin, HttpMethod.POST, retryPath, null, null), 202).path("state").asText()).isEqualTo("ALREADY_DUE");
        assertThat(trade.queryForObject("SELECT COUNT(*) FROM inventory_retry_audit WHERE command_id=? AND actor_id=? AND attempts=1",
                Long.class, id, admin.id())).isOne();
        relay.dispatchOne();
        assertThat(state(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(text("SELECT result_event_id FROM inventory_saga_outbox WHERE order_id=?", order))
                .isEqualTo(report.path("inventory").path("eventId").asText());
        assertThat(RESERVE_POSTS.get()).isEqualTo(posts + 1);
        assertThat(COMMAND_GETS.get()).isEqualTo(gets + 3);
        expect(call(admin, HttpMethod.POST, retryPath, null, null), 409);
        assertThat(trade.queryForObject("SELECT COUNT(*) FROM inventory_retry_audit WHERE command_id=?", Long.class, id)).isOne();
        assertThat(expect(call(buyer, HttpMethod.POST, "/api/orders", body(coupon, 2), key), 200).path("state").asText())
                .isEqualTo("PENDING_PAYMENT");
        assertThat(expect(call(buyer, HttpMethod.POST, "/api/orders/" + order + "/inventory-cancel", null, null), 200)
                .path("state").asText()).isEqualTo("RESERVATION_CANCELING");
        relay.dispatchOne();
        assertThat(state(order)).isEqualTo("CLOSED");
        assertThat(stock()).isZero();
        assertThat(couponState(coupon)).isEqualTo("AVAILABLE");
        assertThat(trade.queryForObject("SELECT COUNT(*) FROM inventory_stock", Long.class)).isZero();
        System.out.println("DAY31 SAGA_HTTP committedResponseDropped=true originalQueryRecovered=true couponReleased=true localStockUnchanged=true");
        System.out.println("DAY34 RETRY absentAndUnavailableDistinct=true observedCommit=true sameIdQueryOnly=true "
                + "duplicateScheduleNoop=true audited=true permissionsChecked=true");
    }

    @Test
    void multiSkuInsufficiencyLeavesBothStocksUnchangedAndReleasesCoupon() throws Exception {
        long coupon = claim();
        String otherCode = UUID.randomUUID().toString();
        trade.update("""
                INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by)
                SELECT product_id,?,'second',2000,?,? FROM catalog_sku WHERE id=?
                """, otherCode, admin.id(), admin.id(), sku);
        long second = trade.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?", Long.class, otherCode);
        try (var connection = DriverManager.getConnection(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword());
             var insert = connection.prepareStatement("INSERT INTO inventory_stock(sku_id,physical) VALUES (?,1)")) {
            insert.setLong(1, second);
            insert.executeUpdate();
        }
        var body = Map.of("pricing", Map.of("items", List.of(Map.of("skuId", Long.toString(sku), "quantity", 2),
                        Map.of("skuId", Long.toString(second), "quantity", 2)), "couponClaimId", Long.toString(coupon)),
                "receiver", "fixture", "address", "fixture");
        long order = expect(call(buyer, HttpMethod.POST, "/api/orders", body, UUID.randomUUID().toString()), 201).path("id").asLong();
        relay.dispatchOne();
        var report = expect(call(admin, HttpMethod.GET, "/api/admin/orders/" + order + "/reconciliation", null, null), 200);
        assertThat(report.path("orderState").asText()).isEqualTo("RESERVATION_FAILED");
        assertThat(report.path("inventory").path("rejectionCode").asText()).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(stock()).isZero();
        assertThat(inventory("SELECT reserved FROM inventory_stock WHERE sku_id=?", second)).isZero();
        assertThat(couponState(coupon)).isEqualTo("AVAILABLE");
        System.out.println("DAY34 T04 bothSkusUnchanged=true couponReleased=true terminalReceipt=true");
    }

    @Test
    void paymentAndClosureRaceMatchesInventoryAndTheProviderWinner() throws Exception {
        long coupon = claim();
        long order = created(coupon, 2, UUID.randomUUID().toString());
        relay.dispatchOne();
        var prepared = payments.prepare(order, buyer.id());
        String intent = "/api/provider/intents/" + prepared.intentId();
        var createIntent = json.writeValueAsBytes(Map.of("orderId", Long.toString(order),
                "amountCents", prepared.amountCents(), "currency", "CNY"));
        assertThat(provider.request("PUT", intent, createIntent).path("state").asText()).isEqualTo("OPEN");
        trade.update("UPDATE trade_order SET created_at=TIMESTAMPADD(MINUTE,-16,CURRENT_TIMESTAMP(6)) WHERE id=?", order);
        var barrier = new CyclicBarrier(2);
        String paymentOutcome;
        try (var workers = Executors.newFixedThreadPool(2)) {
            var pay = workers.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    return provider.request("POST", intent + "/pay", new byte[0]).path("state").asText();
                } catch (dev.commerceflow.trade.payments.PaymentTypes.Conflict closed) {
                    return closed.code;
                }
            });
            var close = workers.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return closure.close(order, buyer.id());
            });
            paymentOutcome = pay.get(20, TimeUnit.SECONDS);
            close.get(20, TimeUnit.SECONDS);
        }
        closure.close(order, buyer.id());
        relay.dispatchOne();
        var report = expect(call(admin, HttpMethod.GET, "/api/admin/orders/" + order + "/reconciliation", null, null), 200);
        assertThat(report.path("orderState").asText()).isIn("PAID", "CLOSED");
        boolean paid = "PAID".equals(report.path("orderState").asText());
        assertThat(paymentOutcome).isEqualTo(paid ? "PAID" : "PROVIDER_CONFLICT");
        assertThat(report.path("provider").path("state").asText()).isEqualTo(paid ? "PAID" : "CLOSED");
        assertThat(report.path("tradePayment").asText()).isEqualTo(paid ? "RECORDED" : "ATTEMPT_ONLY");
        assertThat(report.path("inventory").path("state").asText()).isEqualTo("ACCEPTED");
        assertThat(stock()).isEqualTo(paid ? 2 : 0);
        assertThat(couponState(coupon)).isEqualTo(paid ? "USED" : "AVAILABLE");
        assertThat(report.path("followUp")).isEmpty();
        System.out.println("DAY34 T06 providerWinner=" + (paid ? "PAID" : "CLOSED") + " inventoryMatches=true couponMatches=true");
    }

    @Test
    void reserveBusinessRejectionReturnsCouponAndPersistsQueryableTerminalOrder() throws Exception {
        long coupon = claim();
        long order = created(coupon, 6, UUID.randomUUID().toString());
        relay.dispatchOne();
        assertThat(state(order)).isEqualTo("RESERVATION_FAILED");
        assertThat(couponState(coupon)).isEqualTo("AVAILABLE");
        assertThat(stock()).isZero();
        assertThat(text("SELECT last_error FROM inventory_saga_outbox WHERE order_id=? AND kind='RESERVE'", order))
                .isEqualTo("INSUFFICIENT_STOCK");
        assertThat(expect(call(buyer, HttpMethod.GET, "/api/orders/" + order, null, null), 200).path("state").asText())
                .isEqualTo("RESERVATION_FAILED");
    }

    @Test
    void localApplyFailureKeepsRemoteReceiptRecoverableAndReplaysNoStock() throws Exception {
        long coupon = claim();
        long order = created(coupon, 1, UUID.randomUUID().toString());
        trade.execute("ALTER TABLE inventory_saga_outbox ADD CONSTRAINT fixture_saga_apply_failure CHECK (status<>'APPLIED' OR order_id<>" + order + ")");
        try {
            relay.dispatchOne();
            assertThat(state(order)).isEqualTo("RESERVING");
            assertThat(stock()).isEqualTo(1);
            assertThat(trade.queryForObject("SELECT COUNT(*) FROM trade_outbox WHERE order_id=?", Long.class, order)).isZero();
            assertThat(text("SELECT last_error FROM inventory_saga_outbox WHERE order_id=? AND kind='RESERVE'", order))
                    .isEqualTo("INVENTORY_RESULT_NOT_APPLIED");
        } finally {
            trade.execute("ALTER TABLE inventory_saga_outbox DROP CHECK fixture_saga_apply_failure");
        }
        finishRetry(order);
        assertThat(state(order)).isEqualTo("PENDING_PAYMENT");
        assertThat(stock()).isEqualTo(1);
        assertThat(couponState(coupon)).isEqualTo("RESERVED");
        expect(call(buyer, HttpMethod.POST, "/api/orders/" + order + "/inventory-cancel", null, null), 200);
        relay.dispatchOne();
        assertThat(state(order)).isEqualTo("CLOSED");
        assertThat(stock()).isZero();
        System.out.println("DAY31 APPLY_ROLLBACK remoteCommit=true tradeApplyRolledBack=true recoveredWithoutSecondReserve=true");
    }

    @Test
    void cancellationWhileReserveQueuedNeverMakesBuyerOrderPayable() throws Exception {
        long coupon = claim();
        long order = created(coupon, 2, UUID.randomUUID().toString());
        trade.update("""
                UPDATE inventory_saga_outbox SET next_attempt_at=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP(6))
                WHERE order_id=? AND kind='RESERVE'
                """, order);
        trade.update("UPDATE trade_order SET created_at=TIMESTAMPADD(MINUTE,-16,CURRENT_TIMESTAMP(6)) WHERE id=?", order);
        relay.cancelExpired();
        assertThat(state(order)).isEqualTo("RESERVATION_CANCELING");
        relay.dispatchOne();
        assertThat(state(order)).isEqualTo("CLOSED");
        assertThat(couponState(coupon)).isEqualTo("AVAILABLE");
        assertThat(stock()).isZero();
        String reserveId = text("SELECT command_id FROM inventory_saga_outbox WHERE order_id=? AND kind='RESERVE'", order);
        String path = "/api/admin/orders/" + order + "/reconciliation";
        expect(call(admin, HttpMethod.POST, path + "/commands/" + reserveId + "/retry", null, null), 409);
        finishRetry(order);
        assertThat(state(order)).isEqualTo("CLOSED");
        assertThat(stock()).isZero();
        assertThat(text("SELECT last_error FROM inventory_saga_outbox WHERE order_id=? AND kind='RESERVE'", order))
                .isEqualTo("INVENTORY_STALE_OPERATION");
        var history = expect(call(admin, HttpMethod.GET, path + "?commandId=" + reserveId, null, null), 200);
        assertThat(history.path("inventory").path("rejectionCode").asText()).isEqualTo("INVENTORY_STALE_OPERATION");
        System.out.println("DAY31 CANCEL_FIRST tradeClosed=true delayedReserveRejected=true couponAvailable=true noStockEffect=true");
    }

    @Test
    void appendFailureRollsBackOrderAndCouponBeforeAnyHttp() throws Exception {
        long coupon = claim();
        int previousPosts = RESERVE_POSTS.get();
        long fence = trade.queryForObject("SELECT COALESCE(MAX(id),0) FROM trade_order", Long.class);
        trade.execute("ALTER TABLE inventory_saga_outbox ADD CONSTRAINT fixture_enqueue_failure CHECK (order_id<=" + fence + ")");
        try {
            expect(call(buyer, HttpMethod.POST, "/api/orders", body(coupon, 2), UUID.randomUUID().toString()), 503);
        } finally {
            trade.execute("ALTER TABLE inventory_saga_outbox DROP CHECK fixture_enqueue_failure");
        }
        relay.dispatchOne();
        assertThat(trade.queryForObject("SELECT COUNT(*) FROM trade_order WHERE buyer_id=?", Long.class, buyer.id())).isZero();
        assertThat(couponState(coupon)).isEqualTo("AVAILABLE");
        assertThat(RESERVE_POSTS.get()).isEqualTo(previousPosts);
        assertThat(stock()).isZero();
        assertThat(call(admin, HttpMethod.POST, "/api/admin/inventory/skus/" + sku,
                Map.of("physical", "10", "reason", "isolated pilot"), null).getStatusCode().value()).isEqualTo(409);
        System.out.println("DAY31 APPEND_ROLLBACK noOrder=true couponAvailable=true noHttp=true localWritesRejected=true");
    }

    @Test
    void realPaymentAndBeforeShipRefundRespectReservationAndRelease() throws Exception {
        long coupon = claim();
        long order = created(coupon, 2, UUID.randomUUID().toString());
        expect(call(buyer, HttpMethod.POST, "/api/orders/" + order + "/payment", null, null), 409);
        relay.dispatchOne();
        assertThat(state(order)).isEqualTo("PENDING_PAYMENT");
        pay(order);
        var paid = expect(call(admin, HttpMethod.GET, "/api/admin/orders/" + order + "/reconciliation", null, null), 200);
        assertThat(paid.path("tradePayment").asText()).isEqualTo("RECORDED");
        assertThat(paid.path("provider").path("state").asText()).isEqualTo("PAID");
        assertThat(paid.path("followUp")).isEmpty();
        assertThat(stock()).isEqualTo(2);
        assertThat(physical()).isEqualTo(5);
        assertThat(couponState(coupon)).isEqualTo("USED");
        assertThat(refund(order).path("state").asText()).isEqualTo("REQUESTED");
        assertThat(refund(order).path("state").asText()).isEqualTo("REQUESTED");
        assertThat(stock()).isEqualTo(2);
        relay.dispatchOne();
        assertThat(refund(order).path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(stock()).isZero();
        assertThat(physical()).isEqualTo(5);
        assertThat(couponState(coupon)).isEqualTo("USED");
        System.out.println("DAY31 CUTOVER_PAYMENT_REFUND paymentWaitedForHold=true payDidNotDeduct=true refundConfirmedRelease=true");
    }

    @Test
    void providerCloseWaitsForRemoteReleaseBeforeClosingAndReleasingCoupon() throws Exception {
        long coupon = claim();
        long order = created(coupon, 2, UUID.randomUUID().toString());
        relay.dispatchOne();
        trade.update("UPDATE trade_order SET created_at=TIMESTAMPADD(MINUTE,-16,CURRENT_TIMESTAMP(6)) WHERE id=?", order);
        closureSweep.sweep();
        assertThat(state(order)).isEqualTo("CLOSING");
        assertThat(couponState(coupon)).isEqualTo("RESERVED");
        assertThat(stock()).isEqualTo(2);
        relay.dispatchOne();
        closureSweep.sweep();
        assertThat(expect(call(buyer,HttpMethod.GET,"/api/orders/"+order,null,null),200).path("state").asText()).isEqualTo("CLOSED");
        assertThat(couponState(coupon)).isEqualTo("AVAILABLE");
        assertThat(stock()).isZero();
        var closed = expect(call(admin, HttpMethod.GET, "/api/admin/orders/" + order + "/reconciliation", null, null), 200);
        assertThat(closed.path("provider").path("state").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("provider").path("paymentId").isNull()).isTrue();
        assertThat(closed.path("followUp")).isEmpty();
        System.out.println("DAY31 CUTOVER_CLOSE providerArbitrated=true closeWaitedForRelease=true stockAndCouponReleased=true");
    }

    @Test
    void remoteShipmentAndReturnAdvanceOnlyAfterTheirOwnReceipts() throws Exception {
        long coupon = claim();
        long order = created(coupon, 2, UUID.randomUUID().toString());
        relay.dispatchOne();
        pay(order);
        String path = "/api/operations/orders/" + order;
        expect(call(admin, HttpMethod.POST, path + "/pick", event(), null), 200);
        var shipping = event();
        assertThat(expect(call(admin,HttpMethod.POST,path+"/ship",shipping,null),200).path("state").asText()).isEqualTo("PICKED");
        expect(call(admin,HttpMethod.POST,path+"/ship",shipping,null),200);
        expect(call(buyer,HttpMethod.POST,"/api/orders/"+order+"/refund",null,null),409);
        relay.dispatchOne();
        assertThat(expect(call(admin,HttpMethod.POST,path+"/ship",shipping,null),200).path("state").asText()).isEqualTo("SHIPPED");
        assertThat(physical()).isEqualTo(3);
        assertThat(stock()).isZero();
        assertThat(refund(order).path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(physical()).isEqualTo(3);
        var receipt = event();
        assertThat(expect(call(admin,HttpMethod.POST,path+"/return-receipt",receipt,null),200).path("returnState").asText())
                .isEqualTo("PENDING");
        expect(call(admin,HttpMethod.POST,path+"/return-receipt",receipt,null),200);
        relay.dispatchOne();
        assertThat(expect(call(admin,HttpMethod.POST,path+"/return-receipt",receipt,null),200).path("returnState").asText())
                .isEqualTo("RECEIVED");
        assertThat(physical()).isEqualTo(5);
        assertThat(stock()).isZero();
        assertThat(trade.queryForObject("SELECT COUNT(*) FROM inventory_stock",Long.class)).isZero();
        assertThat(trade.queryForObject("SELECT COUNT(*) FROM inventory_saga_outbox WHERE order_id=? AND status='APPLIED'",
                Long.class,order)).isEqualTo(3);
        System.out.println("DAY31 CUTOVER_FULFILLMENT shipmentAndReturnRemote=true refundBlockedDuringShip=true physicalRestored=true noLocalWrite=true");
    }

    private Map<String, String> event() {
        return Map.of("eventId", UUID.randomUUID().toString());
    }

    private void pay(long order) throws Exception {
        assertThat(expect(call(buyer,HttpMethod.POST,"/api/orders/"+order+"/payment",null,null),200)
                .path("state").asText()).isEqualTo("PAID");
    }

    private JsonNode refund(long order) throws Exception {
        return expect(call(buyer,HttpMethod.POST,"/api/orders/"+order+"/refund",null,null),200);
    }

    private void finishRetry(long order) {
        trade.update("UPDATE inventory_saga_outbox SET next_attempt_at=CURRENT_TIMESTAMP(6) WHERE order_id=? AND status='PENDING'", order);
        relay.dispatchOne();
    }

    private long created(long coupon, int quantity, String key) throws Exception {
        var response = expect(call(buyer, HttpMethod.POST, "/api/orders", body(coupon, quantity), key), 201);
        assertThat(response.path("state").asText()).isEqualTo("RESERVING");
        long order = response.path("id").asLong();
        assertThat(couponState(coupon)).isEqualTo("RESERVED");
        assertThat(stock()).isZero();
        assertThat(trade.queryForObject("SELECT COUNT(*) FROM inventory_saga_outbox WHERE order_id=?", Long.class, order)).isOne();
        return order;
    }

    private Map<String,Object> body(long coupon, int quantity) {
        return Map.of("pricing", Map.of("items", java.util.List.of(Map.of("skuId", Long.toString(sku), "quantity", quantity)),
                        "couponClaimId", Long.toString(coupon)), "receiver", "saga fixture", "address", "saga fixture");
    }

    private long claim() throws Exception {
        var campaign = expect(call(admin, HttpMethod.POST, "/api/admin/coupons",
                Map.of("title","fixture","thresholdCents","1000","discountCents","300","supply",1,
                        "expiresAt",Instant.now().plusSeconds(3600).toString()), null), 201);
        return expect(call(buyer,HttpMethod.POST,"/api/coupons/" + campaign.path("id").asText() + "/claim", null, null), 200)
                .path("id").asLong();
    }

    private String couponState(long coupon) {
        return text("SELECT state FROM coupon_claim WHERE id=?", coupon);
    }

    private String state(long order) {
        return text("SELECT state FROM trade_order WHERE id=?", order);
    }

    private String text(String query, long value) {
        return trade.queryForObject(query, String.class, value);
    }

    private long stock() throws Exception {
        return inventory("SELECT reserved FROM inventory_stock WHERE sku_id=?");
    }

    private long physical() throws Exception {
        return inventory("SELECT physical FROM inventory_stock WHERE sku_id=?");
    }

    private long inventory(String lookup) throws Exception {
        return inventory(lookup, sku);
    }

    private long inventory(String lookup, long productSku) throws Exception {
        try (var connection = DriverManager.getConnection(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword());
             var select = connection.prepareStatement(lookup)) {
            select.setLong(1, productSku);
            try (var row = select.executeQuery()) {
                assertThat(row.next()).isTrue();
                return row.getLong(1);
            }
        }
    }

    private ResponseEntity<String> call(User user, HttpMethod method, String path, Object body, String key) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (user != null) {
            headers.setBearerAuth(user.token());
        }
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    private JsonNode expect(ResponseEntity<String> response, int status) throws Exception {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        return json.readTree(response.getBody());
    }

    private User user(String role) throws Exception {
        String name = "saga" + UUID.randomUUID().toString().replace("-", "");
        var body = Map.of("loginName", name, "password", "fixture-password-123");
        expect(call(null, HttpMethod.POST, "/api/auth/register", body, null), 201);
        var logged = expect(call(null, HttpMethod.POST, "/api/auth/login", body, null), 200);
        long user = logged.path("user").path("id").asLong();
        trade.update("UPDATE app_user SET role=? WHERE id=?", role, user);
        return new User(user, logged.path("accessToken").asText());
    }

    private static String randomHex() {
        var bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private record User(long id, String token) {
        @Override public String toString() { return "User[REDACTED]"; }
    }
}
