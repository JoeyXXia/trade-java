package dev.commerceflow.trade.infrastructure;

import dev.commerceflow.trade.messaging.*;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.*;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import static org.junit.jupiter.api.Assertions.*;

class OutboxRelayIT {
    static OutboxDatabaseFixture db;
    static Network network;
    static GenericContainer<?> namesrv, broker;
    static RocketMqTransport transport;
    static String address;
    static BrokerFaultProxy faultProxy;
    static final String TOPIC = "Day23Outbox";
    static final String GROUP = "Day23Readers";
    static class FixedBroker extends GenericContainer<FixedBroker> {
        FixedBroker(int port) { super(TestImages.locked("ROCKETMQ_IMAGE", "apache/rocketmq")); addFixedExposedPort(port, port); }
        FixedBroker(int port,int mapped) { super(TestImages.locked("ROCKETMQ_IMAGE", "apache/rocketmq")); addFixedExposedPort(mapped, port); }
    }
    @BeforeAll static void start() throws Exception {
        start(false);
    }
    // Only Day27 opts into a loopback TCP fault proxy; other classes retain the original route.
    static void start(boolean faults) throws Exception {
        db = new OutboxDatabaseFixture(); network = Network.newNetwork();
        int port;
        do { try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); } } while (port >= 65535);
        int mapped=port;
        if(faults){faultProxy=new BrokerFaultProxy(mapped);port=faultProxy.port();}
        namesrv = new GenericContainer<>(TestImages.locked("ROCKETMQ_IMAGE", "apache/rocketmq"))
                .withNetwork(network).withNetworkAliases("namesrv")
                .withEnv("JAVA_OPT_EXT", "-Xms64m -Xmx128m -Xmn64m")
                .withCommand("sh", "mqnamesrv").withExposedPorts(9876)
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofSeconds(90));
        namesrv.start();
        broker = new FixedBroker(port,mapped).withNetwork(network)
                .withEnv("JAVA_OPT_EXT", "-Xms128m -Xmx256m -Xmn64m")
                .withCopyToContainer(Transferable.of("brokerClusterName=Day23\nbrokerName=day23-broker\nbrokerId=0\n"
                        + "brokerIP1=127.0.0.1\nlistenPort=" + port + "\nautoCreateTopicEnable=false\n"
                        + "autoCreateSubscriptionGroup=false\nmappedFileSizeCommitLog=16777216\ndiskMaxUsedSpaceRatio=99\n"), "/home/rocketmq/broker.conf")
                .withCommand("sh", "mqbroker", "-n", "namesrv:9876", "-c", "/home/rocketmq/broker.conf")
                .waitingFor(Wait.forLogMessage(".*boot success.*", 1)).withStartupTimeout(Duration.ofSeconds(90));
        broker.start();
        var topic = broker.execInContainer("sh", "mqadmin", "updateTopic", "-n", "namesrv:9876", "-b", "127.0.0.1:" + port, "-t", TOPIC, "-r", "1", "-w", "1");
        assertEquals(0, topic.getExitCode(), topic.getStdout() + topic.getStderr());
        assertTrue(topic.getStdout().contains("success"), topic.getStdout());
        var group = broker.execInContainer("sh", "mqadmin", "updateSubGroup", "-n", "namesrv:9876", "-b", "127.0.0.1:" + port, "-g", GROUP);
        assertEquals(0, group.getExitCode(), group.getStdout() + group.getStderr());
        assertTrue(group.getStdout().contains("success"), group.getStdout());
        address = "127.0.0.1:" + namesrv.getMappedPort(9876);
        transport = new RocketMqTransport(address, TOPIC, "Day23Writers");
        transport.start();
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        MQClientException last = null;
        boolean ready = false;
        do {
            try { if (transport.routeCount() == 1) { ready = true; break; } }
            catch (MQClientException notReady) { last = notReady; }
            Thread.sleep(200);
        } while (System.nanoTime() < deadline);
        if (!ready) throw new AssertionError("Day23 route readiness failed", last);
    }
    @AfterAll static void stop() {
        if (transport != null) transport.close();
        if (broker != null) broker.close();
        if (namesrv != null) namesrv.close();
        if (network != null) network.close();
        if (db != null) db.close();
        if (faultProxy != null) { var proxy=faultProxy;faultProxy=null;proxy.close(); }
    }
    @BeforeEach void reset() { db.reset(); }

    DefaultLitePullConsumer readerAtEnd() throws Exception {
        var reader = transport.consumer(GROUP);
        try {
            reader.start(); var queues = reader.fetchMessageQueues(TOPIC); reader.assign(queues);
            for (var queue : queues) reader.seekToEnd(queue);
            return reader;
        } catch (Exception failure) { reader.shutdown(); throw failure; }
    }
    MessageExt receive(DefaultLitePullConsumer reader, String key) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        do { for (var message : reader.poll(200)) if (key.equals(message.getKeys())) return message; }
        while (System.nanoTime() < deadline);
        throw new AssertionError("No broker message for fixture key");
    }

    @Test void unavailableSenderRetriesWithSameEventIdentity() throws Exception {
        long order = db.order(); String id = db.event(order, "ORDER_CREATED");
        try (var offline = new RocketMqTransport("127.0.0.1:1", TOPIC, "Day23Offline")) {
            offline.start();
            var failed = new OutboxRelay(db.store, offline::send).runBatch(1);
            assertEquals(1, failed.retryScheduled()); assertEquals(0, failed.sent());
            // Check eligibility before producer shutdown, which may itself exceed the backoff.
            assertTrue(db.store.claim(1).isEmpty(), "Backoff must gate immediate retry");
        }
        assertEquals("PENDING", db.jdbc.queryForObject("SELECT state FROM trade_outbox WHERE event_id=?", String.class, id));
        assertEquals(1, db.jdbc.queryForObject("SELECT attempts FROM trade_outbox WHERE event_id=?", Integer.class, id));
        assertNotNull(db.jdbc.queryForObject("SELECT last_error FROM trade_outbox WHERE event_id=?", String.class, id));
        OutboxDatabaseFixture.await(() -> db.jdbc.queryForObject("SELECT next_attempt_at<=UTC_TIMESTAMP(6) FROM trade_outbox WHERE event_id=?", Boolean.class, id));
        var reader = readerAtEnd();
        try {
            var result = new OutboxRelay(db.store, transport::send).runBatch(1);
            assertEquals(1, result.sent());
            assertEquals(id, db.json.readTree(receive(reader, id).getBody()).path("eventId").asText());
            assertEquals("SENT", db.jdbc.queryForObject("SELECT state FROM trade_outbox WHERE event_id=?", String.class, id));
            assertEquals(2, db.jdbc.queryForObject("SELECT attempts FROM trade_outbox WHERE event_id=?", Integer.class, id));
            System.out.println("DAY23 RETRY sameEventId=true failedPending=true backoffHonored=true finalSent=true brokerReceived=true attempts=2");
        } finally { reader.shutdown(); }
    }

    static class ProcessCrash extends Error {}
    @Test void brokerAcceptBeforeLocalMarkCrashesAndRecoveryRedelivers() throws Exception {
        long order = db.order(); String id = db.event(order, "ORDER_CREATED");
        var reader = readerAtEnd();
        try {
            var crash = new OutboxRelay(db.store, (key, body) -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                db.tx.executeWithoutResult(status -> assertEquals(id, db.jdbc.queryForObject(
                        "SELECT event_id FROM trade_outbox WHERE event_id=? FOR UPDATE NOWAIT", String.class, id)));
                transport.send(key, body);
                throw new ProcessCrash(); // Real SEND_OK, before the relay's local mark.
            });
            assertThrows(ProcessCrash.class, () -> crash.runBatch(1));
            var first = receive(reader, id);
            assertEquals("SENDING", db.jdbc.queryForObject("SELECT state FROM trade_outbox WHERE event_id=?", String.class, id));
            assertNull(db.jdbc.queryForObject("SELECT sent_at FROM trade_outbox WHERE event_id=?", java.sql.Timestamp.class, id));
            OutboxDatabaseFixture.await(() -> db.jdbc.queryForObject("SELECT lease_until<=UTC_TIMESTAMP(6) FROM trade_outbox WHERE event_id=?", Boolean.class, id));
            var relay = new OutboxRelay(db.store, transport::send);
            assertEquals(1, relay.runBatch(1).sent());
            var second = receive(reader, id);
            assertArrayEquals(first.getBody(), second.getBody());
            assertEquals(first.getKeys(), second.getKeys());
            assertTrue(second.getQueueOffset() > first.getQueueOffset());
            assertEquals(id, db.json.readTree(second.getBody()).path("eventId").asText());
            assertEquals("SENT", db.jdbc.queryForObject("SELECT state FROM trade_outbox WHERE event_id=?", String.class, id));
            assertEquals(2, db.jdbc.queryForObject("SELECT attempts FROM trade_outbox WHERE event_id=?", Integer.class, id));
            assertEquals(0, relay.runBatch(1).claimed());
            assertTrue(reader.poll(300).isEmpty());
            System.out.println("DAY23 T08 sendAcceptedBeforeMark=true localSending=true recovered=true sameEventId=true sameBody=true brokerDeliveries=2 finalSent=true networkOutsideTx=true sqlRowUnlocked=true");
        } finally { reader.shutdown(); }
    }

    @Test void invalidEnvelopeIsRetainedWithoutPublishing() {
        String id = db.event(db.order(), "ORDER_CREATED");
        db.jdbc.update("UPDATE trade_outbox SET payload=JSON_SET(payload,'$.version',999) WHERE event_id=?", id);
        var calls = new AtomicInteger();
        var relay = new OutboxRelay(db.store, (key, body) -> { calls.incrementAndGet(); transport.send(key, body); });
        var result = relay.runBatch(1);
        assertEquals(0, calls.get()); assertEquals(1, result.retryScheduled());
        assertEquals("PENDING", db.jdbc.queryForObject("SELECT state FROM trade_outbox WHERE event_id=?", String.class, id));
        assertEquals("IllegalArgumentException", db.jdbc.queryForObject("SELECT last_error FROM trade_outbox WHERE event_id=?", String.class, id));
        System.out.println("DAY23 VALIDATION ledgerEnvelopeMismatchRejected=true senderCalls=0 pendingRetained=true");
    }

    @Test void explicitThreeProfilesWireAndRunTheRealScheduledRelay() throws Exception {
        for (String[] disabled : List.of(new String[]{"relay"}, new String[]{"messaging"}, new String[]{"database", "messaging"})) {
            try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles(disabled);
                context.register(OutboxConfiguration.class); context.refresh();
                assertTrue(context.getBeansOfType(OutboxRelay.class).isEmpty());
            }
        }
        String id = db.event(db.order(), "ORDER_CREATED");
        var reader = readerAtEnd();
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("database", "messaging", "relay");
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("day23-scheduled", Map.of(
                    "commerceflow.mq.nameserver", address, "commerceflow.mq.topic", TOPIC,
                    "commerceflow.mq.producer-group", "Day23ScheduledWriters", "commerceflow.outbox.delay-ms", "100",
                    "commerceflow.outbox.batch-size", "1", "commerceflow.outbox.lease-seconds", "10")));
            context.registerBean(org.springframework.jdbc.core.JdbcTemplate.class, () -> db.jdbc);
            context.registerBean(org.springframework.transaction.PlatformTransactionManager.class, () -> db.manager);
            context.registerBean(com.fasterxml.jackson.databind.ObjectMapper.class, () -> db.json);
            context.register(MessagingConfiguration.class, OutboxConfiguration.class); context.refresh();
            OutboxDatabaseFixture.await(() -> "SENT".equals(db.jdbc.queryForObject("SELECT state FROM trade_outbox WHERE event_id=?", String.class, id)));
            assertEquals(id, db.json.readTree(receive(reader, id).getBody()).path("eventId").asText());
            assertEquals(1, db.jdbc.queryForObject("SELECT attempts FROM trade_outbox WHERE event_id=?", Integer.class, id));
            System.out.println("DAY23 SCHEDULER explicitProfilesRequired=true realScheduledSend=true finalSent=true brokerReceived=true");
        } finally { reader.shutdown(); }
    }
}
