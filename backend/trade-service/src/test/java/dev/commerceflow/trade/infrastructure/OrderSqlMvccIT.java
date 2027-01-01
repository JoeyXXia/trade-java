package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.orders.OrderService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

/** Isolated SQL/read-model fixtures, not completed business orders or a capacity benchmark. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("database")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OrderSqlMvccIT {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("cf_sql_mvcc").withUsername("sql_test").withPassword("container-only");

    @DynamicPropertySource static void properties(DynamicPropertyRegistry p) {
        if (!MYSQL.isRunning()) MYSQL.start();
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        p.add("spring.datasource.url", MYSQL::getJdbcUrl);
        p.add("spring.datasource.username", MYSQL::getUsername);
        p.add("spring.datasource.password", MYSQL::getPassword);
        byte[] secret = new byte[64]; new java.security.SecureRandom().nextBytes(secret);
        p.add("commerceflow.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(secret));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired OrderService orders;
    @Autowired PlatformTransactionManager manager;
    @Autowired ObjectMapper json;
    final Map<String, Object> evidence = new LinkedHashMap<>();

    @BeforeAll void seedReadModelOnly() throws Exception {
        evidence.put("mysqlVersion", jdbc.queryForObject("SELECT VERSION()", String.class));
        evidence.put("mysqlImage", TestImages.locked("MYSQL_IMAGE", "mysql").asCanonicalNameString());
        evidence.put("defaultIsolation", jdbc.queryForObject("SELECT @@transaction_isolation", String.class));
        evidence.put("fixtureScope", "Disposable SQL/read-model fixture; no inventory/payment/outbox business claims");
        evidence.put("host", Map.of("os", System.getProperty("os.name"), "arch", System.getProperty("os.arch"),
                "java", System.getProperty("java.version"), "processors", Runtime.getRuntime().availableProcessors()));
        var users = new ArrayList<Object[]>();
        for (int i = 1; i <= 100; i++) users.add(new Object[]{i, "sql-fixture-" + i, "not-a-login-password"});
        jdbc.batchUpdate("INSERT INTO app_user(id,login_name,password_hash) VALUES (?,?,?)", users);
        jdbc.update("INSERT INTO catalog_product(id,title,description,published,created_by,updated_by) VALUES (1,'SQL fixture','read model only',TRUE,1,1)");
        for (int i = 1; i <= 5; i++) jdbc.update("INSERT INTO catalog_sku(id,product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,1,?,'SQL fixture',1000,1,1)", i, "sql-sku-" + i);
        // Fixed cardinality/distribution and timestamps, independent of wall clock and test order.
        for (int start = 1; start <= 10_000; start += 500) {
            var rows = new ArrayList<Object[]>(); var prices = new ArrayList<Object[]>(); var lines = new ArrayList<Object[]>();
            for (int id = start; id < start + 500; id++) {
                int buyer = 1 + (id - 1) % 100;
                int count = id == 1 ? 1 : id == 2 ? 5 : 3;
                rows.add(new Object[]{id, buyer, id % 20 == 0 ? "RESERVING" : "PENDING_PAYMENT", "before", "SQL fixture", Timestamp.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(id))});
                prices.add(new Object[]{id, buyer, "0".repeat(64), count * 1000L, count * 1000L + 1000});
                for (int sku = 1; sku <= count; sku++) lines.add(new Object[]{id, sku});
            }
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                jdbc.batchUpdate("INSERT INTO trade_order(id,buyer_id,state,receiver,address,created_at) VALUES (?,?,?,?,?,?)", rows);
                jdbc.batchUpdate("INSERT INTO price_snapshot(order_id,buyer_id,request_hash,subtotal_cents,discount_cents,shipping_cents,payable_cents) VALUES (?,?,?,?,0,1000,?)", prices);
                jdbc.batchUpdate("INSERT INTO price_snapshot_line(order_id,sku_id,sku_name,unit_price_cents,quantity,product_version) VALUES (?,?,'SQL fixture',1000,1,0)", lines);
            });
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order", Long.class)).isEqualTo(10_000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM price_snapshot_line", Long.class)).isEqualTo(30_000);
        jdbc.execute("ANALYZE TABLE trade_order,price_snapshot,price_snapshot_line");
        evidence.put("fixture", Map.of("orders", 10_000, "buyers", 100, "reserving", 500, "pendingPayment", 9500,
                "priceSnapshots", 10_000, "snapshotLines", 30_000, "lineCounts", "order1=1/order2=5/others=3"));
    }

    Connection connection(int isolation) throws SQLException {
        Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        c.setTransactionIsolation(isolation);
        try (var s = c.createStatement()) { s.execute("SET SESSION innodb_lock_wait_timeout=15"); }
        c.setAutoCommit(false);
        return c;
    }

    static Object scalar(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(20);
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            try (var r = s.executeQuery()) { assertThat(r.next()).isTrue(); return r.getObject(1); }
        }
    }

    static int update(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(20);
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            return s.executeUpdate();
        }
    }

    static final class Timeline {
        final long start = System.nanoTime();
        final List<Map<String, Object>> events = new ArrayList<>();
        void add(String action, Object value) {
            events.add(Map.of("sequence", events.size() + 1, "elapsedMicros", (System.nanoTime() - start) / 1000,
                    "action", action, "value", value));
        }
    }

    @Test @Order(1) void readCommittedSeesEachCommittedReadAndNewRangeRow() throws Exception {
        visibility(Connection.TRANSACTION_READ_COMMITTED, 1, 20_001, false);
    }

    @Test @Order(2) void repeatableReadKeepsSnapshotButCurrentReadAndUpdateSeeLatest() throws Exception {
        visibility(Connection.TRANSACTION_REPEATABLE_READ, 2, 20_002, true);
    }

    void visibility(int isolation, long id, long inserted, boolean rr) throws Exception {
        var t = new Timeline();
        try (var a = connection(isolation); var b = connection(isolation)) {
            t.add("A/B connection ids", List.of(scalar(a, "SELECT CONNECTION_ID()"), scalar(b, "SELECT CONNECTION_ID()")));
            assertThat(scalar(a, "SELECT @@transaction_isolation")).isEqualTo(rr ? "REPEATABLE-READ" : "READ-COMMITTED");
            t.add("A initial snapshot", scalar(a, "SELECT receiver FROM trade_order WHERE id=?", id));
            assertThat(t.events.getLast().get("value")).isEqualTo("before");
            assertThat(((Number)scalar(a, "SELECT COUNT(*) FROM trade_order WHERE id BETWEEN ? AND ?", inserted, inserted + 1)).longValue()).isZero();
            t.add("A initial range count", 0);
            assertThat(update(b, "UPDATE trade_order SET receiver='after' WHERE id=?", id)).isOne();
            update(b, "INSERT INTO trade_order(id,buyer_id,receiver,address) VALUES (?,1,'range','SQL fixture')", inserted);
            b.commit(); t.add("B committed update and insert", List.of(id, inserted));
            Object second = scalar(a, "SELECT receiver FROM trade_order WHERE id=?", id);
            t.add("A second consistent read", second); assertThat(second).isEqualTo(rr ? "before" : "after");
            long count = ((Number)scalar(a, "SELECT COUNT(*) FROM trade_order WHERE id BETWEEN ? AND ?", inserted, inserted + 1)).longValue();
            t.add("A second range count", count); assertThat(count).isEqualTo(rr ? 0 : 1);
            Object current = scalar(a, "SELECT receiver FROM trade_order WHERE id=? FOR UPDATE", id);
            t.add("A current read FOR UPDATE", current); assertThat(current).isEqualTo("after");
            Object third = scalar(a, "SELECT receiver FROM trade_order WHERE id=?", id);
            t.add("A consistent read after locking read", third); assertThat(third).isEqualTo(rr ? "before" : "after");
            assertThat(update(a, "UPDATE trade_order SET receiver=CONCAT(receiver,'-own') WHERE id=?", id)).isOne();
            Object own = scalar(a, "SELECT receiver FROM trade_order WHERE id=?", id);
            t.add("A sees own update based on latest row", own); assertThat(own).isEqualTo("after-own");
            a.rollback(); t.add("A rollback", "own write discarded; B commit retained");
        }
        assertThat(jdbc.queryForObject("SELECT receiver FROM trade_order WHERE id=?", String.class, id)).isEqualTo("after");
        record(rr ? "repeatableRead" : "readCommitted", t.events);
    }

    @Test @Order(3) void repeatableReadSnapshotStartsAtFirstConsistentReadNotBegin() throws Exception {
        var t = new Timeline();
        try (var a = connection(Connection.TRANSACTION_REPEATABLE_READ); var b = connection(Connection.TRANSACTION_REPEATABLE_READ)) {
            // Explicit BEGIN, with no table consistent read before B's commit.
            try (var s = a.createStatement()) { s.execute("START TRANSACTION"); }
            t.add("A START TRANSACTION", "no consistent table read yet");
            update(b, "UPDATE trade_order SET receiver='committed-before-first-read' WHERE id=3");
            b.commit(); t.add("B commit", "committed-before-first-read");
            Object first = scalar(a, "SELECT receiver FROM trade_order WHERE id=3");
            t.add("A first consistent read", first); assertThat(first).isEqualTo("committed-before-first-read");
            a.rollback();
        }
        record("snapshotCreation", t.events);
    }

    @Test @Order(4) void observeRealPrimaryKeyLockWaitAndResumeAfterCommit() throws Exception {
        var t = new Timeline();
        try (var a = connection(Connection.TRANSACTION_REPEATABLE_READ);
             var b = connection(Connection.TRANSACTION_REPEATABLE_READ);
             var observer = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var pool = Executors.newSingleThreadExecutor()) {
            long aid = ((Number)scalar(a, "SELECT CONNECTION_ID()")).longValue();
            long bid = ((Number)scalar(b, "SELECT CONNECTION_ID()")).longValue();
            assertThat(update(a, "UPDATE trade_order SET receiver='lock-A' WHERE id=4")).isOne();
            t.add("A holds X lock", aid);
            Future<Integer> blocked = pool.submit(() -> {
                int changed = update(b, "UPDATE trade_order SET receiver=CONCAT(receiver,'+B') WHERE id=4");
                b.commit(); return changed;
            });
            try {
                String waiting = null;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline) {
                    try (var s = observer.prepareStatement("""
                            SELECT CONCAT(l.OBJECT_NAME,':',l.INDEX_NAME,':',l.LOCK_MODE)
                            FROM performance_schema.data_lock_waits w
                            JOIN performance_schema.threads r ON r.THREAD_ID=w.REQUESTING_THREAD_ID
                            JOIN performance_schema.threads h ON h.THREAD_ID=w.BLOCKING_THREAD_ID
                            JOIN performance_schema.data_locks l ON l.ENGINE=w.ENGINE AND l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
                            WHERE r.PROCESSLIST_ID=? AND h.PROCESSLIST_ID=? AND l.OBJECT_SCHEMA='cf_sql_mvcc'
                            """)) {
                        s.setQueryTimeout(2); s.setLong(1, bid); s.setLong(2, aid);
                        try (var r = s.executeQuery()) { if (r.next()) waiting = r.getString(1); }
                    }
                    if (waiting != null) break;
                    assertThat(blocked.isDone()).as("B must really be waiting, not already completed").isFalse();
                    Thread.sleep(20);
                }
                assertThat(waiting).as("MySQL data_lock_waits must expose A blocking B").isNotNull().contains("trade_order:PRIMARY:X");
                t.add("observer verified B waiting on A", waiting);
                assertThat(blocked.isDone()).isFalse();
                a.commit(); t.add("A commit releases lock", aid);
                assertThat(blocked.get(10, TimeUnit.SECONDS)).isOne(); t.add("B update and commit completed", bid);
                assertThat(jdbc.queryForObject("SELECT receiver FROM trade_order WHERE id=4", String.class)).isEqualTo("lock-A+B");
            } finally { a.rollback(); }
        }
        record("primaryKeyLockWait", t.events);
    }

    @Test @Order(5) void preserveActualPlansAndIndexDefinitionsWithoutTuning() throws Exception {
        var cases = new LinkedHashMap<String, String>();
        cases.put("existingDetail", "SELECT id,state,receiver,address,created_at FROM trade_order WHERE id=101 AND buyer_id=1");
        cases.put("candidateBuyerPageNotAnApi", "SELECT id,state,created_at FROM trade_order WHERE buyer_id=1 ORDER BY id DESC LIMIT 20");
        cases.put("existingSagaExpiryScan", "SELECT id,buyer_id FROM trade_order WHERE state='RESERVING' AND created_at<=TIMESTAMPADD(MINUTE,-15,CURRENT_TIMESTAMP(6)) ORDER BY created_at,id LIMIT 50");
        var plans = new LinkedHashMap<String, Object>();
        for (var entry : cases.entrySet()) {
            var traditional = jdbc.queryForList("EXPLAIN " + entry.getValue());
            String structured = jdbc.queryForObject("EXPLAIN FORMAT=JSON " + entry.getValue(), String.class);
            String actual = jdbc.queryForObject("EXPLAIN ANALYZE " + entry.getValue(), String.class);
            assertThat(traditional).isNotEmpty(); assertThat(json.readTree(structured).has("query_block")).isTrue();
            assertThat(actual).contains("actual time=");
            plans.put(entry.getKey(), Map.of("sql", entry.getValue(), "explain", traditional,
                    "json", json.readTree(structured), "analyze", actual));
        }
        record("plans", plans);
        record("indexes", jdbc.queryForList("SHOW INDEX FROM trade_order"));
    }

    static long selectCount(Connection c) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery("SHOW SESSION STATUS LIKE 'Com_select'")) {
            assertThat(r.next()).isTrue(); return r.getLong(2);
        }
    }

    long detailSelects(long buyer, List<Long> ids, int expectedLines) {
        var jwt = Jwt.withTokenValue("test-context-only").header("alg", "HS512").subject(Long.toString(buyer))
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_BUYER"))));
        try {
            return Objects.requireNonNull(new TransactionTemplate(manager).execute(tx -> jdbc.execute((ConnectionCallback<Long>) c -> {
                long before = selectCount(c);
                for (long id : ids) assertThat(orders.get(id).price().lines()).hasSize(expectedLines);
                return selectCount(c) - before;
            })));
        } finally { SecurityContextHolder.clearContext(); }
    }

    @Test @Order(6) void detailQueryCountIsConstantAcrossLineCountsButRepeatedDetailsGrowLinearly() throws Exception {
        // Count server-side SELECT commands on the same transaction-bound connection; SHOW is not Com_select.
        long oneLine = detailSelects(1, List.of(1L), 1);
        long fiveLines = detailSelects(2, List.of(2L), 5);
        long tenDetails = detailSelects(1, java.util.stream.LongStream.range(1, 11).map(i -> i * 100 + 1).boxed().toList(), 3);
        assertThat(oneLine).isEqualTo(3); assertThat(fiveLines).isEqualTo(3); assertThat(tenDetails).isEqualTo(30);
        record("queryCounts", Map.of("oneLineDetail", oneLine, "fiveLineDetail", fiveLines, "tenDetails", tenDetails,
                "measurement", "MySQL session Com_select delta around real Spring-proxied OrderService.get in one bound transaction",
                "interpretation", "No per-line N+1; calling detail per order is 3N SELECTs. No order-list API or batch optimization added."));
    }

    void record(String name, Object data) throws Exception {
        evidence.put(name, data);
        System.out.println("DAY44 " + name + " " + json.writeValueAsString(data));
    }

    @AfterAll void saveEvidence() throws Exception {
        Path target = Path.of("target/day44-sql-mvcc.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, json.writerWithDefaultPrettyPrinter().writeValueAsString(evidence) + "\n");
    }
}
