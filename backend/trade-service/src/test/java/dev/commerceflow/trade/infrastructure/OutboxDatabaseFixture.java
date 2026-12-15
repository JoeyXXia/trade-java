package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.messaging.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;

/** Each test class owns a separate real database, including the V14->V15 upgrade. */
final class OutboxDatabaseFixture implements AutoCloseable {
    final MySQLContainer<?> mysql = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("day23_outbox").withUsername("outbox_test").withPassword("container-only");
    final ObjectMapper json = new ObjectMapper();
    final JdbcTemplate jdbc;
    final DataSourceTransactionManager manager;
    final TransactionTemplate tx;
    final OutboxStore store;
    final long buyer;
    static final List<String> TYPES = List.of("ORDER_CREATED","ORDER_PAID","ORDER_SHIPPED",
            "ORDER_DELIVERED","REFUND_SUCCEEDED","ORDER_RETURNED");

    OutboxDatabaseFixture() throws Exception {this("latest");}
    OutboxDatabaseFixture(String target) throws Exception {
        mysql.start();
        Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .locations("classpath:db/migration").target("14").cleanDisabled(true).load().migrate();
        var source = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        jdbc = new JdbcTemplate(source); manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES ('outbox-fixture','not-a-login-password','BUYER')");
        buyer = jdbc.queryForObject("SELECT id FROM app_user WHERE login_name='outbox-fixture'", Long.class);
        long order = order();
        for (int i = 0; i < TYPES.size(); i++) {
            String event = UUID.randomUUID().toString();
            String payload = json.writeValueAsString(Map.of("eventId", event, "schemaVersion", 1,
                    "eventType", TYPES.get(i), "orderId", Long.toString(order),
                    "aggregateId", "return_" + order, "traceId", "historical-fixture",
                    "occurredAt", Instant.parse("2026-01-01T00:00:00Z").plusSeconds(i).toString()));
            jdbc.update("INSERT INTO trade_outbox(event_id,order_id,event_type,schema_version,payload,created_at) VALUES (?,?,?,1,?,?)",
                    event, order, TYPES.get(i), payload, Timestamp.from(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(i)));
        }
        Flyway.configure().dataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())
                .locations("classpath:db/migration").target(target).cleanDisabled(true).load().migrate();
        var historical = jdbc.queryForList("SELECT aggregate_version,payload FROM trade_outbox ORDER BY aggregate_version");
        assertEquals(6, historical.size());
        for (int i = 0; i < historical.size(); i++) {
            var event = json.readTree(historical.get(i).get("payload").toString());
            assertEquals(i + 1, event.path("version").asLong());
            assertEquals(Long.toString(order), event.path("aggregateId").asText());
            assertEquals("ORDER", event.path("aggregateType").asText());
            assertEquals("historical-fixture", event.path("traceId").asText());
        }
        assertEquals(6L, jdbc.queryForObject("SELECT event_version FROM trade_order WHERE id=?", Long.class, order));
        store = new OutboxStore(jdbc, manager, json, 5);
        System.out.println("DAY23 MIGRATION historicalUnsent=6 canonicalVersions=1..6 aggregate=ORDER");
    }

    long order() {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("INSERT INTO trade_order(buyer_id,receiver,address) VALUES (?,'fixture','fixture')", Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, buyer); return statement;
        }, key);
        return Objects.requireNonNull(key.getKey()).longValue();
    }
    String event(long order, String type) {
        String id = UUID.randomUUID().toString();
        tx.executeWithoutResult(status -> OutboxEvents.append(jdbc, json, order, id, type, Map.of()));
        return id;
    }
    void reset() {
        jdbc.update("DELETE FROM trade_outbox"); jdbc.update("DELETE FROM trade_order");
    }
    static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("Database condition not reached within 15s");
            Thread.sleep(50);
        }
    }
    @Override public void close() { mysql.close(); }
}
