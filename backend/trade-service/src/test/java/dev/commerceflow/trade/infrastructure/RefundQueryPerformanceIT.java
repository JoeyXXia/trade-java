package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

/** Single-client SQL experiment; fixtures are not a completed commerce workflow. */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RefundQueryPerformanceIT {
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("cf_refund_perf").withUsername("refund_test").withPassword("container-only")
            .withUrlParam("connectTimeout", "5000").withUrlParam("socketTimeout", "120000");
    static final String SQL = "SELECT r.order_id,o.buyer_id FROM trade_refund r JOIN trade_order o ON o.id=r.order_id WHERE r.state='REQUESTED' ORDER BY r.order_id LIMIT 50";
    static final int HISTORY = 100_000, WARMUP = 5, SAMPLES = 25, WRITE_SAMPLES = 5;
    static final String MIGRATION = "backend/trade-service/src/main/resources/db/migration/V27__refund_pending_scan_index.sql";
    final ObjectMapper json = new ObjectMapper();
    final Map<String, Object> report = new LinkedHashMap<>();
    final List<Map<String, Object>> phases = new ArrayList<>();

    Flyway migrations(String target) {
        return Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").target(target).cleanDisabled(true).load();
    }

    Connection connection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    static void execute(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement()) { s.setQueryTimeout(90); s.execute(sql); }
    }

    static Object scalar(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) { assertThat(r.next()).isTrue(); return r.getObject(1); }
    }

    static int update(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement()) { s.setQueryTimeout(90); return s.executeUpdate(sql); }
    }

    static String paymentId(String column) { return "CONCAT('10000000-0000-0000-0000-',LPAD(" + column + ",12,'0'))"; }
    static String refundEvent(String column) { return "CONCAT('30000000-0000-0000-0000-',LPAD(" + column + ",12,'0'))"; }

    @BeforeAll void seedFixedHistory() throws Exception {
        String source = Files.readString(TestImages.repositoryRoot().resolve("backend/trade-service/src/main/java/dev/commerceflow/trade/payments/RefundSweep.java"));
        assertThat(source).as("Benchmark must use the exact currently deployed RefundSweep SQL").contains('"' + SQL + '"');
        migrations("26").migrate();
        try (var c = connection()) {
            report.put("mysqlVersion", scalar(c, "SELECT VERSION()"));
            report.put("pageSize", scalar(c, "SELECT @@innodb_page_size"));
            report.put("bufferPoolBytes", scalar(c, "SELECT @@innodb_buffer_pool_size"));
            report.put("flushLogAtCommit", scalar(c, "SELECT @@innodb_flush_log_at_trx_commit"));
            report.put("syncBinlog", scalar(c, "SELECT @@sync_binlog"));
            report.put("java", System.getProperty("java.version"));
            report.put("os", System.getProperty("os.name"));
            report.put("processors", Runtime.getRuntime().availableProcessors());
            report.put("image", TestImages.locked("MYSQL_IMAGE", "mysql").asCanonicalNameString());
            report.put("sql", SQL);
            report.put("method", "Physical index absent/present, A1/B1/A2/B2, single connection/client, identical rows and SQL, full result consumption. Warm cache, no forced index, no cache/DB durability changes.");
            report.put("fixture", Map.of("orders", 101_000, "paymentAttempts", 101_000, "payments", 101_000,
                    "refundHistory", HISTORY, "succeeded", 99_900, "requestedAtTail", 100,
                    "warmupPerPhase", WARMUP, "samplesPerPhase", SAMPLES, "writeSamplesPerPhase", WRITE_SAMPLES,
                    "scope", "SQL fixture with real FK/CHECK constraints; no inventory/provider/Outbox business claims"));
            c.setAutoCommit(false);
            String digit = "(SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)";
            execute(c, "CREATE TEMPORARY TABLE bench_n(n INT PRIMARY KEY) ENGINE=InnoDB");
            execute(c, "INSERT INTO bench_n SELECT a.n+10*b.n+100*c.n+1000*d.n+10000*e.n+100000*f.n+1 AS n FROM "
                    + digit + " a CROSS JOIN " + digit + " b CROSS JOIN " + digit + " c CROSS JOIN " + digit + " d CROSS JOIN " + digit + " e CROSS JOIN " + digit + " f WHERE a.n+10*b.n+100*c.n+1000*d.n+10000*e.n+100000*f.n<101000 ORDER BY n");
            execute(c, "INSERT INTO app_user(id,login_name,password_hash) VALUES (1,'sql-fixture','not-a-login-password')");
            execute(c, "INSERT INTO trade_order(id,buyer_id,state,receiver,address,created_at) SELECT n,1,'PAID','SQL fixture','read model only','2026-01-01 00:00:00' FROM bench_n ORDER BY n");
            execute(c, "INSERT INTO trade_payment_attempt(order_id,intent_id,amount_cents,currency) SELECT n,CONCAT('intent_',n),1000,'CNY' FROM bench_n ORDER BY n");
            execute(c, "INSERT INTO trade_payment(order_id,intent_id,payment_id,event_id,amount_cents,currency,payload_hash,paid_at) SELECT n,CONCAT('intent_',n),"
                    + paymentId("n") + ",CONCAT('20000000-0000-0000-0000-',LPAD(n,12,'0')),1000,'CNY',REPEAT('0',64),'2026-01-01 00:00:00' FROM bench_n ORDER BY n");
            execute(c, "INSERT INTO trade_refund(order_id,refund_id,payment_id,amount_cents,state,event_id,payload_hash,refunded_at) SELECT n,CONCAT('refund_',n),"
                    + paymentId("n") + ",1000,IF(n>99900,'REQUESTED','SUCCEEDED'),IF(n>99900,NULL," + refundEvent("n")
                    + "),IF(n>99900,NULL,REPEAT('0',64)),IF(n>99900,NULL,'2026-01-01 00:00:00') FROM bench_n WHERE n<=100000 ORDER BY n");
            c.commit(); c.setAutoCommit(true);
            execute(c, "ANALYZE TABLE trade_refund,trade_order");
            assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM trade_refund")).intValue()).isEqualTo(HISTORY);
            assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM trade_refund WHERE state='REQUESTED'")).intValue()).isEqualTo(100);
            assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='trade_refund' AND index_name='ix_refund_state_order'")).intValue()).isZero();
        }
        System.out.println("DAY45 ENV " + json.writeValueAsString(report));
    }

    List<Long> readPage(PreparedStatement s) throws SQLException {
        var result = new ArrayList<Long>();
        try (var r = s.executeQuery()) {
            while (r.next()) { result.add(r.getLong(1)); assertThat(r.getLong(2)).isEqualTo(1); }
        }
        return result;
    }

    static Map<String, Long> handlers(Connection c) throws SQLException {
        var result = new TreeMap<String, Long>();
        try (var s = c.createStatement(); var r = s.executeQuery("SHOW SESSION STATUS WHERE Variable_name IN ('Handler_read_key','Handler_read_next','Handler_read_rnd_next','Handler_read_prev')")) {
            while (r.next()) result.put(r.getString(1).toLowerCase(Locale.ROOT), r.getLong(2));
        }
        return result;
    }

    static Map<String, Object> distribution(List<Double> values) {
        var sorted = values.stream().sorted().toList();
        return Map.of("samplesMsInOrder", List.copyOf(values), "p50Ms", sorted.get((int)Math.ceil(sorted.size() * .50) - 1),
                "p95Ms", sorted.get((int)Math.ceil(sorted.size() * .95) - 1), "minMs", sorted.getFirst(), "maxMs", sorted.getLast(),
                "quantile", "nearest rank; 25 read samples / 5 write samples, no confidence or SLA claim");
    }

    Map<String, Object> plans(Connection c) throws Exception {
        var result = new LinkedHashMap<String, Object>();
        try (var s = c.createStatement(); var r = s.executeQuery("EXPLAIN " + SQL)) {
            var rows = new ArrayList<Map<String, Object>>();
            while (r.next()) {
                var row = new LinkedHashMap<String, Object>();
                for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) row.put(r.getMetaData().getColumnLabel(i), r.getObject(i));
                rows.add(row);
            }
            result.put("explain", rows);
        }
        result.put("json", json.readTree((String)scalar(c, "EXPLAIN FORMAT=JSON " + SQL)));
        result.put("analyze", scalar(c, "EXPLAIN ANALYZE " + SQL));
        return result;
    }

    Map<String, Object> space() throws SQLException {
        try (var c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())) {
            var pages = new TreeMap<String, Long>();
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT index_name,stat_value FROM mysql.innodb_index_stats WHERE database_name='cf_refund_perf' AND table_name='trade_refund' AND stat_name='size'")) {
                while (r.next()) pages.put(r.getString(1), r.getLong(2));
            }
            return Map.of("indexPagesFromPersistentStats", pages, "note", "ANALYZE-refreshed allocated-page statistics, not full filesystem/redo/undo bytes");
        }
    }

    Map<String, Object> writes(Connection c) throws Exception {
        var insert = new ArrayList<Double>(); var stateUpdate = new ArrayList<Double>();
        c.setAutoCommit(false);
        try {
            for (int i = 0; i < WRITE_SAMPLES; i++) {
                long started = System.nanoTime();
                int inserted = update(c, "INSERT INTO trade_refund(order_id,refund_id,payment_id,amount_cents) SELECT order_id,CONCAT('refund_',order_id),payment_id,1000 FROM trade_payment WHERE order_id>100000 ORDER BY order_id");
                c.commit(); insert.add((System.nanoTime() - started) / 1e6);
                assertThat(inserted).isEqualTo(1000);
                assertThat(update(c, "DELETE FROM trade_refund WHERE order_id>100000")).isEqualTo(1000); c.commit();
                started = System.nanoTime();
                int changed = update(c, "UPDATE trade_refund SET state='REQUESTED',event_id=NULL,payload_hash=NULL,refunded_at=NULL WHERE order_id BETWEEN 50001 AND 51000");
                c.commit(); stateUpdate.add((System.nanoTime() - started) / 1e6);
                assertThat(changed).isEqualTo(1000);
                assertThat(update(c, "UPDATE trade_refund SET state='SUCCEEDED',event_id=" + refundEvent("order_id") + ",payload_hash=REPEAT('0',64),refunded_at='2026-01-01 00:00:00' WHERE order_id BETWEEN 50001 AND 51000")).isEqualTo(1000); c.commit();
            }
        } finally { c.rollback(); c.setAutoCommit(true); }
        assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM trade_refund")).intValue()).isEqualTo(HISTORY);
        assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM trade_refund WHERE state='REQUESTED'")).intValue()).isEqualTo(100);
        return Map.of("insert1000IncludingCommit", distribution(insert), "update1000IncludingCommit", distribution(stateUpdate),
                "method", "Five actual committed batches each, same IDs; untimed cleanup restores rows after every batch. No concurrent load; includes FK/CHECK/other indexes/commit, not isolated index CPU cost.");
    }

    Map<String, Object> measure(String name, boolean indexed) throws Exception {
        var phase = new LinkedHashMap<String, Object>(); phase.put("name", name); phase.put("indexed", indexed);
        try (var c = connection(); var s = c.prepareStatement(SQL)) {
            s.setQueryTimeout(30);
            List<Long> expected = java.util.stream.LongStream.rangeClosed(99901, 99950).boxed().toList();
            for (int i = 0; i < WARMUP; i++) assertThat(readPage(s)).isEqualTo(expected);
            var times = new ArrayList<Double>();
            for (int i = 0; i < SAMPLES; i++) {
                long started = System.nanoTime(); var ids = readPage(s); long elapsed = System.nanoTime() - started;
                assertThat(ids).isEqualTo(expected); times.add(elapsed / 1e6);
            }
            var before = handlers(c); assertThat(readPage(s)).isEqualTo(expected); var after = handlers(c);
            var delta = new TreeMap<String, Long>(); before.forEach((k,v) -> delta.put(k, after.get(k) - v));
            phase.put("read", distribution(times)); phase.put("handlerDeltaOneIdenticalRead", delta);
            phase.put("returnedOrderIds", expected); phase.put("plans", plans(c));
            phase.put("writes", writes(c)); execute(c, "ANALYZE TABLE trade_refund");
            phase.put("space", space());
        }
        phases.add(phase); report.put("phases", phases);
        System.out.println("DAY45 PHASE " + json.writeValueAsString(phase));
        return phase;
    }

    long traversed(Map<String, Object> phase) {
        @SuppressWarnings("unchecked") var h = (Map<String, Long>)phase.get("handlerDeltaOneIdenticalRead");
        return h.get("handler_read_next") + h.get("handler_read_rnd_next") + h.get("handler_read_prev");
    }

    @Test @Order(1) void compareSameQueryAcrossPhysicalIndexAbsentPresentAbsentPresent() throws Exception {
        var a1 = measure("A1_V26_absent", false);
        long start = System.nanoTime(); assertThat(migrations("27").migrate().migrationsExecuted).isOne();
        report.put("v27MigrationMsIncludingFlyway", (System.nanoTime() - start) / 1e6);
        var b1 = measure("B1_V27_present", true);
        try (var c = connection()) { execute(c, "ALTER TABLE trade_refund DROP INDEX ix_refund_state_order, ALGORITHM=INPLACE, LOCK=NONE"); }
        var a2 = measure("A2_test_only_physical_drop", false);
        String ddl = Files.readString(TestImages.repositoryRoot().resolve(MIGRATION));
        start = System.nanoTime();
        try (var c = connection()) { execute(c, ddl); }
        report.put("testOnlyRecreateDdlMs", (System.nanoTime() - start) / 1e6);
        var b2 = measure("B2_test_only_same_ddl_recreate", true);
        // Structural regression guard; wall-clock gains are recorded, never a flaky timing gate.
        assertThat(traversed(b1)).isLessThan(traversed(a1)); assertThat(traversed(b2)).isLessThan(traversed(a2));
        migrations("27").validate(); assertThat(migrations("27").migrate().migrationsExecuted).isZero();
        report.put("upgradeValidatedAndSecondMigrationNoOp", true);
    }

    @Test @Order(2) void migratedQueuePreservesFirstNextAndEmptyPagesAndNonUniqueState() throws Exception {
        try (var c = connection(); var s = c.prepareStatement(SQL)) {
            assertThat(readPage(s)).isEqualTo(java.util.stream.LongStream.rangeClosed(99901, 99950).boxed().toList());
            c.setAutoCommit(false);
            try {
                execute(c, "UPDATE trade_refund SET state='SUCCEEDED',event_id=" + refundEvent("order_id") + ",payload_hash=REPEAT('0',64),refunded_at='2026-01-01 00:00:00' WHERE order_id BETWEEN 99901 AND 99950");
                assertThat(readPage(s)).isEqualTo(java.util.stream.LongStream.rangeClosed(99951, 100000).boxed().toList());
                execute(c, "UPDATE trade_refund SET state='SUCCEEDED',event_id=" + refundEvent("order_id") + ",payload_hash=REPEAT('0',64),refunded_at='2026-01-01 00:00:00' WHERE state='REQUESTED'");
                assertThat(readPage(s)).isEmpty();
            } finally { c.rollback(); c.setAutoCommit(true); }
            assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='trade_refund' AND index_name='ix_refund_state_order' AND non_unique=1")).intValue()).isEqualTo(2);
            assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM trade_refund WHERE state='REQUESTED'")).intValue()).isEqualTo(100);
            assertThat(((Number)scalar(c, "SELECT COUNT(*) FROM trade_refund r JOIN trade_payment p ON p.payment_id=r.payment_id WHERE p.order_id<>r.order_id OR p.amount_cents<>r.amount_cents")).intValue()).isZero();
        }
        report.put("queueSemantics", "first50/next50/empty/rollback restored100, nonunique(state,order_id), FK/payment mappings unchanged");
        System.out.println("DAY45 SEMANTICS " + report.get("queueSemantics"));
    }

    @AfterAll void save() throws Exception {
        Path output = Path.of("target/day45-refund-query.json"); Files.createDirectories(output.getParent());
        Files.writeString(output, json.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n");
    }
}
