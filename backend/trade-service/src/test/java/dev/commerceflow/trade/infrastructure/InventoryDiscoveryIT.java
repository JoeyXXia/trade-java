package dev.commerceflow.trade.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.inventory.InventoryReservationRelay;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "commerceflow.inventory.pilot-enabled=true",
        "commerceflow.inventory.delay-ms=600000",
        "commerceflow.inventory.expiry-delay-ms=600000"
})
@ActiveProfiles({"database", "inventory-saga", "inventory-discovery"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class InventoryDiscoveryIT {
    private static final String OFFSET = "nacos.server.grpc.port.offset";
    private static final String GROUP = "DAY32_" + UUID.randomUUID().toString().replace("-", "");
    private static final String TOKEN = randomHex();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static String previousOffset;
    private static Endpoint first;
    private static Endpoint second;

    @Container
    static final MySQLContainer<?> TRADE = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("discovery_trade").withUsername("discovery_trade_app").withPassword(randomHex());

    @Container
    static final MySQLContainer<?> INVENTORY = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("discovery_inventory").withUsername("discovery_inventory_app").withPassword(randomHex());

    @Container
    static final GenericContainer<?> NACOS = new GenericContainer<>(TestImages.locked("NACOS_IMAGE", "nacos/nacos-server"))
            .withEnv("MODE", "standalone")
            .withEnv("NACOS_AUTH_ENABLE", "false")
            .withEnv("NACOS_AUTH_ADMIN_ENABLE", "false")
            .withEnv("NACOS_AUTH_CONSOLE_ENABLE", "false")
            .withEnv("NACOS_AUTH_TOKEN", Base64.getEncoder().encodeToString(randomBytes(48)))
            .withEnv("NACOS_AUTH_IDENTITY_KEY", "cf-day32-test")
            .withEnv("NACOS_AUTH_IDENTITY_VALUE", randomHex())
            .withEnv("JVM_XMS", "256m").withEnv("JVM_XMX", "512m").withEnv("JVM_XMN", "128m")
            .withExposedPorts(8848, 9848)
            .waitingFor(Wait.forHttp("/nacos/v3/admin/core/state/readiness").forPort(8848)
                    .withStartupTimeout(Duration.ofSeconds(100)));

    @Autowired DiscoveryClient discovery;
    @Autowired InventoryReservationRelay relay;
    @Autowired JdbcTemplate trade;
    @Autowired ObjectMapper json;
    @Autowired TestRestTemplate browser;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry props) throws Exception {
        previousOffset = System.getProperty(OFFSET);
        System.setProperty(OFFSET, Integer.toString(NACOS.getMappedPort(9848) - NACOS.getMappedPort(8848)));
        Flyway.configure().dataSource(TRADE.getJdbcUrl(), TRADE.getUsername(), TRADE.getPassword())
                .locations("classpath:db/migration").load().migrate();
        Flyway.configure().dataSource(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword())
                .locations("filesystem:" + inventoryModule().resolve("src/main/resources/db/inventory")).load().migrate();
        first = launch("first");
        byte[] secret = new byte[64];
        new SecureRandom().nextBytes(secret);
        props.add("spring.datasource.url", TRADE::getJdbcUrl);
        props.add("spring.datasource.username", TRADE::getUsername);
        props.add("spring.datasource.password", TRADE::getPassword);
        props.add("commerceflow.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(secret));
        props.add("spring.cloud.nacos.discovery.server-addr", InventoryDiscoveryIT::nacosAddress);
        props.add("spring.cloud.nacos.discovery.group", () -> GROUP);
        props.add("commerceflow.inventory.command-token", () -> TOKEN);
    }

    @Test
    void discoversARealReplacementAndReadsTheOriginalCommittedReceipt() throws Exception {
        await(() -> ports().equals(List.of(first.port())));
        var credentials = Map.of("loginName", "discovery-fixture", "password", "fixture-password-123");
        assertThat(browser.postForEntity("/api/auth/register", credentials, String.class).getStatusCode().value()).isEqualTo(201);
        var login = json.readTree(browser.postForEntity("/api/auth/login", credentials, String.class).getBody());
        long buyer = login.path("user").path("id").asLong();
        String publicJwt = login.path("accessToken").asText();
        trade.update("INSERT INTO catalog_product(id,title,description,published,created_by,updated_by) VALUES (51,'fixture','fixture',TRUE,?,?)",
                buyer, buyer);
        trade.update("INSERT INTO catalog_sku(id,product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (51,51,'DAY32','fixture',1500,?,?)",
                buyer, buyer);
        try (var connection = DriverManager.getConnection(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword());
             var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO inventory_stock(sku_id,physical) VALUES (51,5)");
        }
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(publicJwt);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        String forgedTrace = UUID.randomUUID().toString();
        headers.set("X-Trace-Id", forgedTrace);
        var body = Map.of("pricing", Map.of("items", List.of(Map.of("skuId", "51", "quantity", 2))),
                "receiver", "fixture", "address", "fixture");
        var created = browser.exchange("/api/orders", HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        long order = json.readTree(created.getBody()).path("id").asLong();
        String trace = created.getHeaders().getFirst("X-Trace-Id");
        assertThat(trace).isNotBlank().isNotEqualTo(forgedTrace);
        var command = trade.queryForMap("SELECT command_id,trace_id,payload FROM inventory_saga_outbox WHERE order_id=?", order);
        assertThat(command.get("trace_id")).isEqualTo(trace);

        String path = "/internal/inventory/v1/reservations/" + order + "/reserve";
        var bad = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + first.port() + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").header("X-User-Id", Long.toString(buyer))
                .header("X-Role", "ADMIN").header("X-Trace-Id", forgedTrace)
                .header("Authorization", "Bearer " + publicJwt)
                .POST(HttpRequest.BodyPublishers.ofString((String) command.get("payload"))).build();
        assertThat(HTTP.send(bad, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        assertThat(inventoryCount("SELECT COUNT(*) FROM inventory_command")).isZero();

        long observed;
        // Hold a genuine InnoDB row lock so the authenticated request reaches inventory but cannot answer promptly.
        try (var connection = DriverManager.getConnection(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword());
             var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            try (var locked = statement.executeQuery("SELECT sku_id FROM inventory_stock WHERE sku_id=51 FOR UPDATE")) {
                assertThat(locked.next()).isTrue();
            }
            long started = System.nanoTime();
            relay.dispatchOne();
            observed = Duration.ofNanos(System.nanoTime() - started).toMillis();
            assertThat(trade.queryForObject("SELECT last_error FROM inventory_saga_outbox WHERE order_id=?", String.class, order))
                    .isEqualTo("INVENTORY_RESPONSE_UNKNOWN");
            assertThat(observed).isBetween(1000L, 8000L);
            assertThat(inventoryCount("SELECT COUNT(*) FROM inventory_command")).isZero();
            connection.rollback();
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (inventoryCount("SELECT COUNT(*) FROM inventory_command") == 0 && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(inventoryCount("SELECT COUNT(*) FROM inventory_command")).isOne();
        assertThat(inventoryCount("SELECT reserved FROM inventory_stock WHERE sku_id=51")).isEqualTo(2);

        second = launch("second");
        await(() -> ports().size() == 2 && ports().containsAll(List.of(first.port(), second.port())));
        stop(first);
        assertThat(first.process().isAlive()).isFalse();
        await(() -> ports().equals(List.of(second.port())));
        trade.update("UPDATE inventory_saga_outbox SET next_attempt_at=CURRENT_TIMESTAMP(6) WHERE order_id=?", order);
        relay.dispatchOne();
        assertThat(trade.queryForObject("SELECT state FROM trade_order WHERE id=?", String.class, order)).isEqualTo("PENDING_PAYMENT");
        assertThat(trade.queryForObject("SELECT attempts FROM inventory_saga_outbox WHERE order_id=?", Integer.class, order)).isEqualTo(2);
        assertThat(trade.queryForObject("SELECT result->>'$.traceId' FROM inventory_saga_outbox WHERE order_id=?", String.class, order))
                .isEqualTo(trace);
        assertThat(trade.queryForObject("SELECT payload->>'$.traceId' FROM trade_outbox WHERE order_id=?", String.class, order))
                .isEqualTo(trace);
        assertThat(inventoryCount("SELECT COUNT(*) FROM inventory_command")).isOne();
        assertThat(inventoryCount("SELECT COUNT(*) FROM inventory_event WHERE stock_version=1")).isOne();
        assertThat(inventoryCount("SELECT reserved FROM inventory_stock WHERE sku_id=51")).isEqualTo(2);
        System.out.println("DAY32 DISCOVERY twoRegistered=true exitedDeregistered=true sameReceipt=true sameTrace=true "
                + "forgedPublicIdentityRejected=true oneStockEffect=true observedReadTimeoutMs=" + observed);
    }

    private List<Integer> ports() {
        return discovery.getInstances("inventory-service").stream().map(instance -> instance.getPort()).sorted().toList();
    }

    private static long inventoryCount(String query) throws Exception {
        try (var connection = DriverManager.getConnection(INVENTORY.getJdbcUrl(), INVENTORY.getUsername(), INVENTORY.getPassword());
             var statement = connection.createStatement(); var row = statement.executeQuery(query)) {
            assertThat(row.next()).isTrue();
            return row.getLong(1);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(200);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static Endpoint launch(String name) throws Exception {
        Path target = inventoryModule().resolve("target");
        Path log = target.resolve("inventory-day32-" + name + ".log");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-D" + OFFSET + "=" + System.getProperty(OFFSET), "-jar",
                target.resolve("inventory-service-0.1.0-SNAPSHOT.jar").toString(),
                "--spring.profiles.active=inventory-discovery", "--server.port=0")
                .redirectErrorStream(true).redirectOutput(log.toFile());
        process.environment().put("NACOS_SERVER_ADDR", nacosAddress());
        process.environment().put("NACOS_GROUP", GROUP);
        process.environment().put("INVENTORY_DB_URL", INVENTORY.getJdbcUrl());
        process.environment().put("INVENTORY_DB_USER", INVENTORY.getUsername());
        process.environment().put("INVENTORY_DB_PASSWORD", INVENTORY.getPassword());
        process.environment().put("INVENTORY_COMMAND_TOKEN", TOKEN);
        var started = process.start();
        try {
            var line = Pattern.compile("Tomcat started on port (\\d+)");
            long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
            while (started.isAlive() && System.nanoTime() < deadline) {
                var matcher = line.matcher(Files.readString(log));
                if (matcher.find()) {
                    return new Endpoint(started, Integer.parseInt(matcher.group(1)));
                }
                Thread.sleep(150);
            }
            throw new IllegalStateException("Inventory startup failed; inspect " + log);
        } catch (Exception failure) {
            started.destroyForcibly();
            throw failure;
        }
    }

    @AfterAll
    static void cleanup() throws InterruptedException {
        try {
            stop(first);
            stop(second);
        } finally {
            if (previousOffset == null) {
                System.clearProperty(OFFSET);
            } else {
                System.setProperty(OFFSET, previousOffset);
            }
        }
    }

    private static void stop(Endpoint endpoint) throws InterruptedException {
        if (endpoint != null && endpoint.process().isAlive()) {
            endpoint.process().destroy();
            if (!endpoint.process().waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                endpoint.process().destroyForcibly().waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    private static String nacosAddress() {
        return NACOS.getHost() + ":" + NACOS.getMappedPort(8848);
    }

    private static Path inventoryModule() {
        return TestImages.repositoryRoot().resolve("backend/inventory-service");
    }

    private static String randomHex() {
        return HexFormat.of().formatHex(randomBytes(32));
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private record Endpoint(Process process, int port) {}
}
