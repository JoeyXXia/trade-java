package dev.commerceflow.inventory;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

@Testcontainers
class InventoryServiceIT {
    private static final Path ROOT = Path.of(System.getProperty("commerceflow.root"));
    private static final String APP = token();
    private static final String MIGRATION = token();
    private static final String TRADE_APP = token();
    private static final String TRADE_MIGRATION = token();
    private static final String TOKEN = token();
    private static final String LEGACY_COMMAND = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>(image())
            .withDatabaseName("commerceflow_inventory").withUsername("bootstrap").withPassword(token())
            .withEnv("INVENTORY_APP_PASSWORD", APP).withEnv("INVENTORY_MIGRATION_PASSWORD", MIGRATION)
            .withEnv("TRADE_APP_PASSWORD", TRADE_APP).withEnv("TRADE_MIGRATION_PASSWORD", TRADE_MIGRATION)
            .withCopyFileToContainer(script("deploy/inventory/10-inventory-users.sh"),
                    "/docker-entrypoint-initdb.d/10-inventory-users.sh")
            .withCopyFileToContainer(script("deploy/mysql/init/10-create-trade-users.sh"), "/tmp/trade-users.sh");

    private static Process service;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        execute("root", MYSQL.getPassword(), "CREATE DATABASE commerceflow_trade");
        assertThat(MYSQL.execInContainer("env", "MYSQL_DATABASE=commerceflow_trade", "bash", "/tmp/trade-users.sh")
                .getExitCode()).isZero();
        var tradeFlyway = Flyway.configure().dataSource(url("commerceflow_trade"), "trade_migrator", TRADE_MIGRATION)
                .locations("filesystem:" + ROOT.resolve("backend/trade-service/src/main/resources/db/migration"))
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("18"))
                .cleanDisabled(true).load();
        assertThat(tradeFlyway.migrate().targetSchemaVersion).isEqualTo("18");
        execute("root", MYSQL.getPassword(), "CREATE TABLE commerceflow_trade.sentinel(id INT PRIMARY KEY)");

        assertThat(Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "inventory_migrator", MIGRATION)
                .locations("classpath:db/inventory").cleanDisabled(true)
                .target(org.flywaydb.core.api.MigrationVersion.fromVersion("1")).load()
                .migrate().migrationsExecuted).isOne();
        execute("inventory_app", APP, """
                INSERT INTO inventory_reservation(order_id,buyer_id,creation_token,state)
                VALUES (930,9,'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa','RELEASED')
                """);
        execute("inventory_app", APP, """
                INSERT INTO inventory_command(command_id,order_id,request_hash,outcome)
                VALUES ('%s',930,REPEAT('0',64),
                  '{"schemaVersion":1,"eventId":"eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee",
                    "eventType":"INVENTORY_RELEASED","commandId":"%s","orderId":"930","operationVersion":"9",
                    "occurredAt":"2026-01-01T00:00:00Z","traceId":"ffffffff-ffff-4fff-8fff-ffffffffffff"}')
                """.formatted(LEGACY_COMMAND, LEGACY_COMMAND));
        var flyway = migration();
        assertThat(flyway.migrate().migrationsExecuted).isOne();
        assertThat(flyway.migrate().migrationsExecuted).isZero();

        // Explicit fixture, separate from migration and startup.
        execute("inventory_app", APP, """
                INSERT INTO inventory_stock(sku_id,physical) VALUES
                (101,10),(102,1),(103,10),(104,5),(105,5),(106,5),(9007199254740993,10)
                """);

        Path target = ROOT.resolve("backend/inventory-service/target");
        Path jar = target.resolve("inventory-service-0.1.0-SNAPSHOT.jar");
        Path log = target.resolve("inventory-jar-smoke.log");
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(),
                "-jar", jar.toString(), "--server.port=0").redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("INVENTORY_DB_URL", MYSQL.getJdbcUrl());
        builder.environment().put("INVENTORY_DB_PASSWORD", APP);
        builder.environment().put("INVENTORY_COMMAND_TOKEN", TOKEN);
        service = builder.start();
        var pattern = Pattern.compile("Tomcat started on port (\\d+)");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        while (service.isAlive() && System.nanoTime() < deadline) {
            var match = pattern.matcher(Files.readString(log));
            if (match.find()) {
                port = Integer.parseInt(match.group(1));
            }
            if (port != 0 && send("GET", "/actuator/health", null, null).statusCode() == 200) {
                break;
            }
            Thread.sleep(100);
        }
        assertThat(port).as("packaged inventory startup; see target/inventory-jar-smoke.log").isPositive();
        assertThat(service.pid()).isNotEqualTo(ProcessHandle.current().pid());
        assertThat(send("GET", "/actuator/health", null, null).statusCode()).isEqualTo(200);
    }

    @AfterAll
    static void stop() throws InterruptedException {
        if (service != null) {
            service.destroy();
            if (!service.waitFor(8, TimeUnit.SECONDS)) {
                service.destroyForcibly();
                service.waitFor(8, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void tradeAccountCannotWriteInventoryAndInventoryCannotWriteTradeOrDdl() throws Exception {
        try (var trade = DriverManager.getConnection(url("commerceflow_trade"), "trade_app", TRADE_APP);
             var statement = trade.createStatement()) {
            assertThat(statement.executeUpdate("INSERT INTO sentinel VALUES (1)")).isOne();
            assertThatThrownBy(() -> statement.executeUpdate(
                    "UPDATE commerceflow_inventory.inventory_stock SET physical=0 WHERE sku_id=101"))
                    .isInstanceOfSatisfying(SQLException.class, InventoryServiceIT::tableDenied);
        }
        assertThatThrownBy(() -> execute("inventory_app", APP, "INSERT INTO commerceflow_trade.sentinel VALUES (2)"))
                .isInstanceOfSatisfying(SQLException.class, InventoryServiceIT::tableDenied);
        assertThatThrownBy(() -> execute("inventory_app", APP, "CREATE TABLE forbidden_table(id INT)"))
                .isInstanceOfSatisfying(SQLException.class, InventoryServiceIT::tableDenied);
        System.out.println("DAY30 PERMISSIONS tradeOwnWrite=true tradeToInventoryDenied=1142 inventoryToTradeDenied=1142 inventoryDdlDenied=1142");
    }

    @Test
    void reserveReleaseReplayAndQueryKeepOneStockEffect() throws Exception {
        String order = "9007199254740993";
        String reserveId = UUID.randomUUID().toString();
        String releaseId = UUID.randomUUID().toString();
        String ordered = "[{\"skuId\":\"101\",\"quantity\":2},{\"skuId\":\"9007199254740993\",\"quantity\":3}]";
        String reversed = "[{\"skuId\":\"9007199254740993\",\"quantity\":3},{\"skuId\":\"101\",\"quantity\":2}]";
        var first = ok("reserve", order, reserve(order, reserveId, ordered));
        assertThat(first.path("eventType").asText()).isEqualTo("INVENTORY_RESERVED");
        assertThat(first.path("orderId").asText()).isEqualTo(order);
        assertThat(first.path("operationVersion").asText()).isEqualTo("1");
        assertThat(ok("reserve", order, reserve(order, reserveId, reversed))).isEqualTo(first);
        assertThat(send("POST", base(order) + "/reserve", reserve(order, reserveId, ordered.replace(":2", ":3")), TOKEN)
                .statusCode()).isEqualTo(409);
        assertThat(queryResult(order, reserveId)).isEqualTo(first);
        assertThat(send("GET", base("42") + "/commands/" + reserveId, null, TOKEN).statusCode()).isEqualTo(404);
        assertThat(number("SELECT reserved FROM inventory_stock WHERE sku_id=101")).isEqualTo(2L);

        String release = """
                {"schemaVersion":1,"commandId":"%s","orderId":"%s","buyerId":"9","operationVersion":"2","reason":"Order closed"}
                """.formatted(releaseId, order);
        var released = ok("release", order, release);
        assertThat(released.path("eventType").asText()).isEqualTo("INVENTORY_RELEASED");
        assertThat(ok("release", order, release)).isEqualTo(released);
        assertThat(queryResult(order, releaseId)).isEqualTo(released);
        assertThat(number("SELECT reserved FROM inventory_stock WHERE sku_id=101")).isZero();
        assertThat(number("SELECT COUNT(*) FROM inventory_event WHERE order_id=9007199254740993")).isEqualTo(4L);
        System.out.println("DAY30 HTTP packageProcess=true reserveAndReleaseReplayStable=true lookupStable=true auditRows=4");
    }

    @Test
    void rejectsBadIdentityAndWireTypesBeforeWriting() throws Exception {
        String order = "500";
        String path = base(order) + "/reserve";
        String request = reserve(order, UUID.randomUUID().toString(), one("102", 1));
        assertThat(send("POST", path, request, null).statusCode()).isEqualTo(401);
        assertThat(send("POST", path, request, "untrusted").statusCode()).isEqualTo(401);
        assertThat(send("POST", path, request.replace("\"500\"", "500"), TOKEN).statusCode()).isEqualTo(400);
        assertThat(send("POST", path, request.replace("\"schemaVersion\":1", "\"schemaVersion\":2"), TOKEN)
                .statusCode()).isEqualTo(400);
        assertThat(send("POST", path, request.replace("\"quantity\":1", "\"quantity\":\"1\""), TOKEN)
                .statusCode()).isEqualTo(400);
        assertThat(send("POST", base("501") + "/reserve", request, TOKEN).statusCode()).isEqualTo(400);
        assertThat(send("POST", path, request + " ".repeat(16384), TOKEN).statusCode()).isEqualTo(413);
        assertThat(number("SELECT COUNT(*) FROM inventory_command WHERE order_id=500")).isZero();
        assertThat(number("SELECT reserved FROM inventory_stock WHERE sku_id=102")).isZero();
    }

    @Test
    void realConcurrentCommandsNeverOverbookAndRejectionIsDurable() throws Exception {
        String one = reserve("601", UUID.randomUUID().toString(), one("104", 4));
        String two = reserve("602", UUID.randomUUID().toString(), one("104", 4));
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var left = pool.submit(() -> { barrier.await(8, TimeUnit.SECONDS); return ok("reserve", "601", one); });
            var right = pool.submit(() -> { barrier.await(8, TimeUnit.SECONDS); return ok("reserve", "602", two); });
            var responses = java.util.List.of(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
            assertThat(responses).extracting(r -> r.path("eventType").asText())
                    .containsExactlyInAnyOrder("INVENTORY_RESERVED", "INVENTORY_REJECTED");
            var rejected = responses.stream().filter(r -> r.path("eventType").asText().equals("INVENTORY_REJECTED"))
                    .findFirst().orElseThrow();
            assertThat(rejected.path("rejectionCode").asText()).isEqualTo("INSUFFICIENT_STOCK");
            assertThat(queryResult(rejected.path("orderId").asText(), rejected.path("commandId").asText())).isEqualTo(rejected);
        }
        assertThat(number("SELECT reserved FROM inventory_stock WHERE sku_id=104")).isEqualTo(4L);
        assertThat(number("SELECT COUNT(*) FROM inventory_event WHERE sku_id=104")).isOne();
    }

    @Test
    void ledgerFailureRollsBackStockAndCommandAndAllowsSameIdRetry() throws Exception {
        String id = UUID.randomUUID().toString();
        String request = reserve("700", id, "[{\"skuId\":\"103\",\"quantity\":2},{\"skuId\":\"105\",\"quantity\":1}]");
        execute("root", MYSQL.getPassword(), """
                ALTER TABLE inventory_event ADD CONSTRAINT fixture_rollback CHECK (order_id<>700 OR sku_id<>105)
                """);
        try {
            assertThat(send("POST", base("700") + "/reserve", request, TOKEN).statusCode()).isEqualTo(500);
            assertThat(send("GET", base("700") + "/commands/" + id, null, TOKEN).statusCode()).isEqualTo(404);
            assertThat(number("SELECT SUM(reserved) FROM inventory_stock WHERE sku_id IN (103,105)")).isZero();
            assertThat(number("SELECT COUNT(*) FROM inventory_reservation WHERE order_id=700")).isZero();
            assertThat(number("SELECT COUNT(*) FROM inventory_event WHERE order_id=700")).isZero();
        } finally {
            execute("root", MYSQL.getPassword(), "ALTER TABLE inventory_event DROP CHECK fixture_rollback");
        }
        assertThat(ok("reserve", "700", request).path("eventType").asText()).isEqualTo("INVENTORY_RESERVED");
        assertThat(number("SELECT SUM(reserved) FROM inventory_stock WHERE sku_id IN (103,105)")).isEqualTo(3L);
        System.out.println("DAY30 ROLLBACK status=500 noCommand=true noHold=true noStockMutation=true sameIdRecovery=true");
    }

    @Test
    void cancelBeforeReservePersistsTombstoneAndNeverTouchesStock() throws Exception {
        String order = "901";
        String cancelId = UUID.randomUUID().toString();
        String release = """
                {"schemaVersion":1,"commandId":"%s","orderId":"%s","buyerId":"9","operationVersion":"2","reason":"Canceled"}
                """.formatted(cancelId, order);
        var canceled = ok("release", order, release);
        assertThat(canceled.path("eventType").asText()).isEqualTo("INVENTORY_RELEASED");
        assertThat(ok("release", order, release)).isEqualTo(canceled);
        assertThat(queryResult(order, cancelId)).isEqualTo(canceled);

        String reserveId = UUID.randomUUID().toString();
        String reserve = reserve(order, reserveId, one("106", 2));
        var stale = ok("reserve", order, reserve);
        assertThat(stale.path("rejectionCode").asText()).isEqualTo("INVENTORY_STALE_OPERATION");
        assertThat(ok("reserve", order, reserve)).isEqualTo(stale);
        assertThat(queryResult(order, reserveId)).isEqualTo(stale);
        var later = ok("reserve", order, reserve(order, UUID.randomUUID().toString(), one("106", 2))
                .replace("\"operationVersion\":\"1\"", "\"operationVersion\":\"3\""));
        assertThat(later.path("rejectionCode").asText()).isEqualTo("INVENTORY_STATE_CONFLICT");
        assertThat(number("SELECT COUNT(*) FROM inventory_reservation WHERE order_id=901 AND state='RELEASED'")).isOne();
        assertThat(number("SELECT COUNT(*) FROM inventory_reservation_line WHERE order_id=901")).isZero();
        assertThat(number("SELECT COUNT(*) FROM inventory_event WHERE order_id=901")).isZero();
        assertThat(number("SELECT reserved FROM inventory_stock WHERE sku_id=106")).isZero();
        System.out.println("DAY31 TOMBSTONE staleRejected=true newerCannotReopen=true replayAndQuery=true stockUnchanged=true");
    }

    @Test
    void upgradeRecoversPriorSuccessfulCommandVersionAndReceipt() throws Exception {
        assertThat(number("SELECT operation_version FROM inventory_reservation WHERE order_id=930")).isEqualTo(9);
        var previous = queryResult("930", LEGACY_COMMAND);
        assertThat(previous.path("eventType").asText()).isEqualTo("INVENTORY_RELEASED");
        assertThat(previous.path("operationVersion").asText()).isEqualTo("9");
        var stale = ok("reserve", "930", reserve("930", UUID.randomUUID().toString(), one("106", 1)));
        assertThat(stale.path("rejectionCode").asText()).isEqualTo("INVENTORY_STALE_OPERATION");
        assertThat(number("SELECT operation_version FROM inventory_reservation WHERE order_id=930")).isEqualTo(9);
        System.out.println("DAY31 UPGRADE priorReceiptQueryable=true highestSuccessfulVersionRestored=true");
    }

    @Test
    void cutoverRehearsalImportsTradeLedgerWithSeparateConnections() throws Exception {
        try (var trade = DriverManager.getConnection(url("commerceflow_trade"), "trade_app", TRADE_APP);
             var legacy = trade.createStatement()) {
            legacy.execute("INSERT INTO app_user(id,login_name,password_hash) VALUES (9,'migration-fixture','test-only')");
            legacy.execute("""
                    INSERT INTO catalog_product(id,title,description,published,created_by,updated_by)
                    VALUES (201,'Migration fixture','Fixture',TRUE,9,9)
                    """);
            legacy.execute("""
                    INSERT INTO catalog_sku(id,product_id,sku_code,name,price_cents,created_by,updated_by)
                    VALUES (201,201,'MIG-201','Fixture',100,9,9)
                    """);
            legacy.execute("INSERT INTO inventory_stock(sku_id,physical,reserved,version) VALUES (201,8,2,1)");
            legacy.execute("""
                    INSERT INTO inventory_reservation(order_id,buyer_id,request_hash,creation_token)
                    VALUES (800,9,SHA2('9|201:2',256),'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa')
                    """);
            legacy.execute("INSERT INTO inventory_reservation_line(order_id,sku_id,quantity) VALUES (800,201,2)");
            legacy.execute("""
                    INSERT INTO inventory_event(id,sku_id,order_id,kind,stock_version,before_physical,before_reserved,
                      after_physical,after_reserved,reason,actor_user_id,trace_id)
                    VALUES ('bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',201,800,'RESERVE',1,8,0,8,2,'Fixture',9,
                      'cccccccc-cccc-4ccc-8ccc-cccccccccccc')
                    """);
        }

        try (var source = DriverManager.getConnection(url("commerceflow_trade"), "trade_app", TRADE_APP);
             var target = DriverManager.getConnection(MYSQL.getJdbcUrl(), "inventory_migrator", MIGRATION)) {
            source.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            source.setReadOnly(true);
            source.setAutoCommit(false);
            target.setAutoCommit(false);
            copyOne(source, target, "inventory_stock", "sku_id,physical,reserved,version,updated_at");
            copyOne(source, target, "inventory_reservation", "order_id,buyer_id,request_hash,creation_token,state,created_at,updated_at");
            copyOne(source, target, "inventory_reservation_line", "order_id,sku_id,quantity,state");
            copyOne(source, target, "inventory_event", "id,sku_id,order_id,kind,stock_version,before_physical,before_reserved,"
                    + "after_physical,after_reserved,reason,actor_user_id,trace_id,created_at");
            target.commit();
            source.rollback();
        }
        var retried = ok("reserve", "800", reserve("800", UUID.randomUUID().toString(), one("201", 2)));
        assertThat(retried.path("eventType").asText()).isEqualTo("INVENTORY_RESERVED");
        assertThat(number("SELECT COUNT(*) FROM inventory_event WHERE order_id=800")).isOne();
        assertThat(number("SELECT reserved FROM inventory_stock WHERE sku_id=201")).isEqualTo(2);
        var released = ok("release", "800", """
                {"schemaVersion":1,"commandId":"%s","orderId":"800","buyerId":"9","operationVersion":"2","reason":"Imported order closed"}
                """.formatted(UUID.randomUUID()));
        assertThat(released.path("eventType").asText()).isEqualTo("INVENTORY_RELEASED");
        assertThat(number("SELECT reserved FROM inventory_stock WHERE sku_id=201")).isZero();
        assertThat(number("SELECT version FROM inventory_stock WHERE sku_id=201")).isEqualTo(2);
        try (var source = DriverManager.getConnection(url("commerceflow_trade"), "trade_app", TRADE_APP);
             var query = source.createStatement(); var row = query.executeQuery("SELECT reserved FROM inventory_stock WHERE sku_id=201")) {
            assertThat(row.next()).isTrue();
            assertThat(row.getLong(1)).isEqualTo(2);
        }
        System.out.println("DAY30 IMPORT tradeSchema=18 inventorySchema=2 copiedTables=4 existingReserveNoDuplicate=true targetRelease=true sourceUnchanged=true");
    }

    private static void copyOne(Connection source, Connection target, String table, String columns) throws SQLException {
        String placeholders = String.join(",", java.util.Collections.nCopies(columns.split(",").length, "?"));
        try (var select = source.createStatement(); var rows = select.executeQuery("SELECT " + columns + " FROM " + table);
             var insert = target.prepareStatement("INSERT INTO " + table + "(" + columns + ") VALUES (" + placeholders + ")")) {
            assertThat(rows.next()).isTrue();
            for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) {
                insert.setObject(column, rows.getObject(column));
            }
            assertThat(insert.executeUpdate()).isOne();
            assertThat(rows.next()).isFalse();
        }
    }

    private static String reserve(String order, String id, String items) {
        return """
                {"schemaVersion":1,"commandId":"%s","orderId":"%s","buyerId":"9","operationVersion":"1","lines":%s}
                """.formatted(id, order, items);
    }

    private static String one(String sku, int quantity) {
        return "[{\"skuId\":\"%s\",\"quantity\":%d}]".formatted(sku, quantity);
    }

    private static String base(String order) {
        return "/internal/inventory/v1/reservations/" + order;
    }

    private static JsonNode ok(String action, String order, String request) throws Exception {
        var response = send("POST", base(order) + "/" + action, request, TOKEN);
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static JsonNode queryResult(String order, String id) throws Exception {
        var response = send("GET", base(order) + "/commands/" + id, null, TOKEN);
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static HttpResponse<String> send(String method, String path, String body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return HTTP.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Flyway migration() {
        return Flyway.configure().dataSource(MYSQL.getJdbcUrl(), "inventory_migrator", MIGRATION)
                .locations("classpath:db/inventory").cleanDisabled(true).load();
    }

    private static void tableDenied(SQLException failure) {
        assertThat(failure.getErrorCode()).isEqualTo(1142);
    }

    private static long number(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "inventory_app", APP);
             var query = connection.createStatement(); var row = query.executeQuery(sql)) {
            assertThat(row.next()).isTrue();
            return row.getLong(1);
        }
    }

    private static void execute(String user, String password, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), user, password);
             var query = connection.createStatement()) {
            query.executeUpdate(sql);
        }
    }

    private static String url(String schema) {
        return "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306) + "/" + schema;
    }

    private static String token() {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        return HexFormat.of().formatHex(random);
    }

    private static MountableFile script(String name) {
        return MountableFile.forHostPath(ROOT.resolve(name), 0755);
    }

    private static DockerImageName image() {
        var properties = new Properties();
        try (var stream = Files.newInputStream(ROOT.resolve("deploy/versions.env"))) {
            properties.load(stream);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
        return DockerImageName.parse(properties.getProperty("MYSQL_IMAGE")).asCompatibleSubstituteFor("mysql");
    }
}
