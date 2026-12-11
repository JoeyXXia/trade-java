package dev.commerceflow.trade.infrastructure;

import dev.commerceflow.trade.messaging.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class OutboxStoreIT {
    static OutboxDatabaseFixture db;
    @BeforeAll static void start() throws Exception { db = new OutboxDatabaseFixture(); }
    @AfterAll static void stop() { if (db != null) db.close(); }
    @BeforeEach void reset() { db.reset(); }

    @Test void rollbackIncludesBusinessRowVersionAndEvent() {
        long order = db.order();
        assertThrows(IllegalStateException.class, () -> db.tx.executeWithoutResult(status -> {
            db.jdbc.update("UPDATE trade_order SET receiver='changed' WHERE id=?", order);
            OutboxEvents.append(db.jdbc, db.json, order, UUID.randomUUID().toString(), "ORDER_CREATED", Map.of());
            throw new IllegalStateException("Injected after business and event writes");
        }));
        assertEquals("fixture", db.jdbc.queryForObject("SELECT receiver FROM trade_order WHERE id=?", String.class, order));
        assertEquals(0L, db.jdbc.queryForObject("SELECT event_version FROM trade_order WHERE id=?", Long.class, order));
        assertEquals(0, db.jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox", Integer.class));
        assertThrows(IllegalStateException.class, () -> OutboxEvents.append(db.jdbc, db.json, order,
                UUID.randomUUID().toString(), "ORDER_CREATED", Map.of()));
        System.out.println("DAY23 TX rollbackBusiness=true rollbackVersion=true rollbackOutbox=true outsideTxRejected=true");
    }

    @Test void allKindsShareCanonicalOrderVersions() throws Exception {
        long order = db.order();
        for (String type : OutboxDatabaseFixture.TYPES) db.event(order, type);
        var claims = db.store.claim(20);
        assertEquals(6, claims.size());
        var versions = new TreeSet<Long>();
        for (var claim : claims) {
            var event = db.json.readTree(db.store.envelope(claim));
            assertEquals(Long.toString(order), event.path("aggregateId").asText());
            assertEquals("ORDER", event.path("aggregateType").asText());
            versions.add(event.path("version").asLong());
        }
        assertEquals(Set.of(1L,2L,3L,4L,5L,6L), versions);
        System.out.println("DAY23 CONTRACT kinds=6 canonicalOrder=true versions=1..6");
    }

    @Test void concurrentAppendsSerializePerOrderVersion() throws Exception {
        long order = db.order();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> db.event(order, "ORDER_CREATED"));
            var two = pool.submit(() -> db.event(order, "ORDER_PAID"));
            one.get(10, TimeUnit.SECONDS); two.get(10, TimeUnit.SECONDS);
        }
        assertEquals(List.of(1L, 2L), db.jdbc.queryForList("SELECT aggregate_version FROM trade_outbox ORDER BY aggregate_version", Long.class));
        assertEquals(2L, db.jdbc.queryForObject("SELECT event_version FROM trade_order WHERE id=?", Long.class, order));
    }

    @Test void concurrentClaimsAreExclusiveAndExpiredOwnersAreFenced() throws Exception {
        db.event(db.order(), "ORDER_CREATED"); db.event(db.order(), "ORDER_CREATED");
        var claimed = new ArrayList<OutboxStore.Claim>();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var one = pool.submit(() -> { start.await(); return db.store.claim(1); });
            var two = pool.submit(() -> { start.await(); return db.store.claim(1); });
            start.countDown(); claimed.addAll(one.get(10, TimeUnit.SECONDS)); claimed.addAll(two.get(10, TimeUnit.SECONDS));
        }
        // SKIP LOCKED promises exclusion, not that each concurrent worker must obtain a row.
        claimed.addAll(db.store.claim(2));
        assertEquals(2, claimed.size());
        assertEquals(2, claimed.stream().map(OutboxStore.Claim::eventId).distinct().count());
        assertTrue(db.store.claim(2).isEmpty());
        OutboxDatabaseFixture.await(() -> db.jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox WHERE lease_until<=UTC_TIMESTAMP(6)", Integer.class) == 2);
        var recovered = db.store.claim(2); assertEquals(2, recovered.size());
        for (var old : claimed) {
            assertFalse(db.store.owned(old)); assertFalse(db.store.sent(old));
            assertFalse(db.store.retry(old, new IllegalStateException("stale")));
        }
        for (var current : recovered) { assertTrue(db.store.owned(current)); assertEquals(2, current.attempt()); }
        System.out.println("DAY23 LEASE exclusiveRows=2 recoveredRows=2 staleMarkRejected=true staleRetryRejected=true");
    }

    @Test void uncommittedBusinessEventCannotBeClaimed() throws Exception {
        long order = db.order(); var written = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var writer = pool.submit(() -> db.tx.executeWithoutResult(status -> {
                OutboxEvents.append(db.jdbc, db.json, order, UUID.randomUUID().toString(), "ORDER_CREATED", Map.of());
                written.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture release timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }));
            try { assertTrue(written.await(10, TimeUnit.SECONDS)); assertTrue(db.store.claim(1).isEmpty()); }
            finally { release.countDown(); }
            writer.get(10, TimeUnit.SECONDS);
        }
        assertEquals(1, db.store.claim(1).size());
        System.out.println("DAY23 TX uncommittedInvisible=true committedClaimable=true");
    }

    @Test void relayRefusesToRunInsideBusinessTransaction() {
        db.event(db.order(), "ORDER_CREATED");
        var relay = new OutboxRelay(db.store, (id, body) -> { fail("Must reject before any send"); });
        assertThrows(IllegalStateException.class, () -> db.tx.executeWithoutResult(status -> relay.runBatch(1)));
        assertEquals(0, db.jdbc.queryForObject("SELECT attempts FROM trade_outbox", Integer.class));
    }
}
