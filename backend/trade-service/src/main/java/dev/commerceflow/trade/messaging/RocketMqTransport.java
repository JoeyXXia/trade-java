package dev.commerceflow.trade.messaging;

import java.util.UUID;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;

/** Ordinary transport only. Callers own durable event identity and business transactions. */
public final class RocketMqTransport implements AutoCloseable {
    private final String nameserver;
    private final String topic;
    private final DefaultMQProducer producer;

    public RocketMqTransport(String nameserver, String topic, String producerGroup) {
        if (nameserver == null || !nameserver.matches("[a-zA-Z0-9._-]+:[0-9]{1,5}(;[a-zA-Z0-9._-]+:[0-9]{1,5})*")) {
            throw new IllegalArgumentException("Explicit host:port NameServer list required");
        }
        for (String endpoint : nameserver.split(";")) {
            int port = Integer.parseInt(endpoint.substring(endpoint.lastIndexOf(':') + 1));
            if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid NameServer port");
        }
        this.nameserver = nameserver;
        this.topic = identifier(topic);
        producer = new DefaultMQProducer(identifier(producerGroup));
        producer.setNamesrvAddr(nameserver);
        producer.setInstanceName("transport-" + UUID.randomUUID());
        producer.setVipChannelEnabled(false);
        producer.setRetryTimesWhenSendFailed(0);
        producer.setRetryAnotherBrokerWhenNotStoreOK(false);
        producer.setSendMsgTimeout(3000);
        producer.setMaxMessageSize(64 * 1024);
    }

    /** Starts the client; does not create topics, send events, or claim broker readiness. */
    public void start() throws MQClientException { producer.start(); }

    /** Route metadata only, never proof of durable delivery or consumer progress. */
    public int routeCount() throws MQClientException { return producer.fetchPublishMessageQueues(topic).size(); }

    public SendResult send(String eventId, byte[] body) throws Exception {
        if (eventId == null || !eventId.matches("[a-zA-Z0-9_-]{1,128}")
                || body == null || body.length == 0 || body.length > 60 * 1024) {
            throw new IllegalArgumentException("Event key and body (1..61440 bytes) required");
        }
        SendResult result = producer.send(new Message(topic, null, eventId, body.clone()), 3000);
        if (result.getSendStatus() != SendStatus.SEND_OK) {
            throw new IllegalStateException("Broker acknowledgement uncertain: " + result.getSendStatus());
        }
        return result;
    }

    /** Explicit assignment, single owner per queue; caller must start/assign/poll/close.
     * No automatic rebalance, business handler, or automatic offset acknowledgement.
     */
    public DefaultLitePullConsumer consumer(String group) {
        var consumer = new DefaultLitePullConsumer(identifier(group));
        consumer.setNamesrvAddr(nameserver);
        consumer.setInstanceName("reader-" + UUID.randomUUID());
        consumer.setVipChannelEnabled(false);
        consumer.setAutoCommit(false);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setPullThreadNums(2);
        consumer.setPullBatchSize(1);
        return consumer;
    }

    public String topic() { return topic; }
    private static String identifier(String value) {
        if (value == null || !value.matches("[a-zA-Z][a-zA-Z0-9_-]{0,126}")) {
            throw new IllegalArgumentException("MQ identifier must be 1..127 safe characters");
        }
        return value;
    }
    @Override public void close() { producer.shutdown(); }
}
