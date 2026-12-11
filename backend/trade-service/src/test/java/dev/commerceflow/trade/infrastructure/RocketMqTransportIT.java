package dev.commerceflow.trade.infrastructure;

import dev.commerceflow.trade.messaging.RocketMqTransport;
import dev.commerceflow.trade.messaging.MessagingConfiguration;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.consumer.store.ReadOffsetType;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import static org.junit.jupiter.api.Assertions.*;

class RocketMqTransportIT {
    static final Network network = Network.newNetwork();
    static final String topic = "Day22Events";
    static final String group = "Day22Readers";
    static GenericContainer<?> namesrv;
    static Broker broker;
    static int port;
    static String address;

    static class Broker extends GenericContainer<Broker> {
        Broker(int port) {
            super(TestImages.locked("ROCKETMQ_IMAGE", "apache/rocketmq"));
            addFixedExposedPort(port, port);
        }
    }

    @BeforeAll static void startBroker() throws Exception {
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        namesrv = new GenericContainer<>(TestImages.locked("ROCKETMQ_IMAGE", "apache/rocketmq"))
                .withNetwork(network).withNetworkAliases("namesrv")
                .withEnv("JAVA_OPT_EXT", "-Xms64m -Xmx128m -Xmn64m")
                .withCommand("sh", "mqnamesrv").withExposedPorts(9876)
                .waitingFor(Wait.forListeningPort()).withStartupTimeout(Duration.ofSeconds(90));
        namesrv.start();
        address = "127.0.0.1:" + namesrv.getMappedPort(9876);
        String config = "brokerClusterName=Day22\nbrokerName=day22-broker\nbrokerId=0\n"
                + "brokerIP1=127.0.0.1\nlistenPort=" + port + "\n"
                + "autoCreateTopicEnable=false\nautoCreateSubscriptionGroup=false\n"
                + "mappedFileSizeCommitLog=16777216\ndiskMaxUsedSpaceRatio=99\n";
        broker = new Broker(port).withNetwork(network)
                .withEnv("JAVA_OPT_EXT", "-Xms128m -Xmx256m -Xmn64m")
                .withCopyToContainer(Transferable.of(config), "/home/rocketmq/broker.conf")
                .withCommand("sh", "mqbroker", "-n", "namesrv:9876", "-c", "/home/rocketmq/broker.conf")
                .waitingFor(Wait.forLogMessage(".*boot success.*", 1))
                .withStartupTimeout(Duration.ofSeconds(90));
        broker.start();
        admin("updateTopic", "-b", "127.0.0.1:" + port, "-t", topic, "-r", "1", "-w", "1");
        admin("updateSubGroup", "-b", "127.0.0.1:" + port, "-g", group);
        awaitTopicRoute();
    }

    // Admin success only confirms broker metadata, not NameServer propagation.
    // This is fixture readiness, not a retry of sends, ACKs, or test assertions.
    static void awaitTopicRoute() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        MQClientException lastFailure = null;
        try (var probe = new RocketMqTransport(address, topic, "Day22RouteReadiness")) {
            probe.start();
            do {
                try {
                    if (probe.routeCount() == 1) {
                        System.out.println("DAY22 READY topic=" + topic + " queues=1");
                        return;
                    }
                } catch (MQClientException notReady) { lastFailure = notReady; }
                Thread.sleep(200);
            } while (System.nanoTime() < deadline);
        }
        throw new AssertionError("Topic route did not become visible within readiness deadline", lastFailure);
    }

    static void admin(String... args) throws Exception {
        var command = new ArrayList<>(List.of("sh", "mqadmin", args[0], "-n", "namesrv:9876"));
        command.addAll(Arrays.asList(args).subList(1, args.length));
        var result = broker.execInContainer(command.toArray(String[]::new));
        assertEquals(0, result.getExitCode(), result.getStdout() + result.getStderr());
        System.out.println("DAY22 ADMIN " + result.getStdout());
    }

    @AfterAll static void stopBroker() {
        if (broker != null) broker.close();
        if (namesrv != null) namesrv.close();
        network.close();
    }

    @Test void ordinarySendReplayAndExplicitOffsetCommit() throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("messaging");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("day22", Map.of(
                    "commerceflow.mq.nameserver", address, "commerceflow.mq.topic", topic,
                    "commerceflow.mq.producer-group", "Day22Writers")));
            context.register(MessagingConfiguration.class);
            context.refresh();
            var transport = context.getBean(RocketMqTransport.class);
            assertEquals(1, transport.routeCount());
            assertEquals(Status.UP, context.getBean(HealthIndicator.class).health().getStatus());
            assertTrue(context.getBeansOfType(DefaultLitePullConsumer.class).isEmpty());
            var consumer = transport.consumer(group);
            try {
                consumer.start();
                var queues = consumer.fetchMessageQueues(topic);
                assertEquals(1, queues.size());
                consumer.assign(queues);
                assertFalse(consumer.isAutoCommit());
                assertTrue(consumer.poll(500).isEmpty(), "Startup must not send business messages");
                byte[] body = "{\"eventId\":\"day22-1\",\"type\":\"TransportProbe\"}".getBytes(StandardCharsets.UTF_8);
                var sent = transport.send("day22-1", body);
                MessageExt received = awaitMessage(consumer);
                assertArrayEquals(body, received.getBody());
                assertEquals("day22-1", received.getKeys());
                assertEquals(topic, received.getTopic());
                assertEquals(sent.getQueueOffset(), received.getQueueOffset());
                MessageQueue queue = sent.getMessageQueue();
                assertTrue(consumer.committed(queue) <= received.getQueueOffset(), "Poll must not commit");
                consumer.seek(queue, received.getQueueOffset());
                assertArrayEquals(body, awaitMessage(consumer).getBody(), "Unacknowledged message replays");
                var unacknowledgedReader = transport.consumer(group);
                try {
                    unacknowledgedReader.start();
                    unacknowledgedReader.assign(List.of(queue));
                    assertArrayEquals(body, awaitMessage(unacknowledgedReader).getBody(),
                            "A fresh reader must replay before acknowledgement");
                } finally { unacknowledgedReader.shutdown(); }
                consumer.commit(Map.of(queue, received.getQueueOffset() + 1), true);
                // persist uses SDK broker offset RPC; only an independent read proves broker persistence.
                var verifier = transport.consumer(group);
                try {
                    verifier.start();
                    verifier.assign(List.of(queue));
                    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                    Long committed;
                    do { committed = verifier.getOffsetStore().readOffset(queue, ReadOffsetType.READ_FROM_STORE);
                        if (committed == received.getQueueOffset() + 1) break;
                        Thread.sleep(100); } while (System.nanoTime() < deadline);
                    assertEquals(received.getQueueOffset() + 1, committed);
                    assertTrue(verifier.poll(500).isEmpty(), "Fresh reader resumes after acknowledged message");
                    System.out.printf("DAY22 FACT topic=%s group=%s key=%s offset=%d committed=%d replay=true startupEmpty=true%n",
                            topic, group, received.getKeys(), received.getQueueOffset(), committed);
                } finally { verifier.shutdown(); }
            } finally { consumer.shutdown(); }
        }
    }

    @Test void invalidInputAndUnavailableNameserverAreNotSuccess() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new RocketMqTransport("", topic, "writers"));
        assertThrows(IllegalArgumentException.class, () -> new RocketMqTransport("localhost:65536", topic, "writers"));
        try (var transport = new RocketMqTransport("127.0.0.1:1", topic, "Day22Offline")) {
            transport.start(); // SDK start alone is not connectivity evidence.
            assertThrows(Exception.class, transport::routeCount);
            assertThrows(IllegalArgumentException.class, () -> transport.send("bad key", new byte[]{1}));
            assertThrows(IllegalArgumentException.class, () -> transport.send("id", new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> transport.send("id", new byte[61441]));
            assertThrows(Exception.class, () -> transport.send("same-event-id", new byte[]{1}));
            System.out.println("DAY22 FACT offlineSend=exception invalidInput=rejected noDatabaseOrOutboxAccess=true");
        }
    }

    static MessageExt awaitMessage(DefaultLitePullConsumer consumer) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        do { var batch = consumer.poll(500); if (!batch.isEmpty()) return batch.getFirst(); }
        while (System.nanoTime() < deadline);
        throw new AssertionError("No real broker message within 20s");
    }
}
