package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.messaging.RocketMqTransport;
import jakarta.annotation.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.common.message.MessageQueue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;

/** Dedicated topic, one explicitly assigned queue and owner. No rebalance or cross-SQL network calls. */
@Component
@Profile("database & flash-sale-orders")
@EnableScheduling
public class FlashSaleOrderWorker {
    private final JdbcTemplate jdbc;
    private final FlashSaleOrderInbox inbox;
    private final TransactionTemplate tx;
    private final RocketMqTransport transport;
    private final DefaultLitePullConsumer reader;
    private final MessageQueue queue;
    private boolean rewindFailed;
    record Claim(String event,String payload,String token,int attempt) {}

    public FlashSaleOrderWorker(JdbcTemplate jdbc,PlatformTransactionManager manager,FlashSaleOrderInbox inbox,
            @Value("${commerceflow.flash-sale.nameserver}") String nameserver,
            @Value("${commerceflow.flash-sale.topic}") String topic,
            @Value("${commerceflow.flash-sale.producer-group}") String producer,
            @Value("${commerceflow.flash-sale.consumer-group}") String consumer,
            @Value("${commerceflow.flash-sale.broker}") String broker,
            @Value("${commerceflow.flash-sale.queue-id}") int queueId) {
        this.jdbc=jdbc; this.inbox=inbox;
        if(queueId<0 || !broker.matches("[a-zA-Z0-9_-]{1,127}")) throw new IllegalArgumentException("Explicit queue owner required");
        tx=new TransactionTemplate(manager); tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transport=new RocketMqTransport(nameserver,topic,producer); reader=transport.consumer(consumer);
        queue=new MessageQueue(topic,broker,queueId);
    }

    @PostConstruct public void start() throws Exception {
        try {
            transport.start(); reader.start();
            if(!reader.fetchMessageQueues(queue.getTopic()).contains(queue)) throw new IllegalArgumentException("Assigned queue missing");
            // Producer may choose any queue; this deployment deliberately requires a one-queue topic.
            if(reader.fetchMessageQueues(queue.getTopic()).size()!=1) throw new IllegalArgumentException("Flash-sale topic must have exactly one queue");
            reader.assign(List.of(queue));
        } catch(Exception failure) { close(); throw failure; }
    }

    private List<Claim> claim() {
        return tx.execute(status -> {
            var rows=jdbc.queryForList("""
                    SELECT event_id,payload,attempts FROM flash_sale_order_outbox WHERE state='PENDING'
                    AND next_attempt_at<=CURRENT_TIMESTAMP(6) AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(6))
                    ORDER BY created_at,event_id LIMIT 10 FOR UPDATE SKIP LOCKED
                    """);
            List<Claim> claims=new ArrayList<>();
            for(var row:rows) {
                String token=UUID.randomUUID().toString(), event=(String)row.get("event_id");
                int attempt=(int)Math.min(Integer.MAX_VALUE,((Number)row.get("attempts")).longValue()+1);
                jdbc.update("UPDATE flash_sale_order_outbox SET lease_token=?,lease_until=TIMESTAMPADD(SECOND,30,NOW(6)),attempts=? WHERE event_id=?",
                        token,attempt,event);
                claims.add(new Claim(event,(String)row.get("payload"),token,attempt));
            }
            return claims;
        });
    }

    public synchronized int runOnce() throws Exception {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Worker owns transactions");
        if(rewindFailed) throw new IllegalStateException("Queue rewind failed; restart owner");
        for(var event:claim()) {
            try {
                transport.send(event.event(),event.payload().getBytes(StandardCharsets.UTF_8));
                jdbc.update("""
                        UPDATE flash_sale_order_outbox SET state='SENT',lease_token=NULL,lease_until=NULL,last_error=NULL
                        WHERE event_id=? AND lease_token=? AND lease_until>NOW(6)
                        """,event.event(),event.token());
            } catch(Exception failure) {
                jdbc.update("""
                        UPDATE flash_sale_order_outbox SET lease_token=NULL,lease_until=NULL,last_error=?,
                        next_attempt_at=TIMESTAMPADD(SECOND,?,NOW(6)) WHERE event_id=? AND lease_token=? AND lease_until>NOW(6)
                        """,failure.getClass().getSimpleName(),Math.min(300,1<<Math.min(event.attempt(),8)),event.event(),event.token());
            }
        }
        var messages=new ArrayList<>(reader.poll(200));
        messages.sort(Comparator.comparingLong(org.apache.rocketmq.common.message.MessageExt::getQueueOffset));
        int consumed=0;
        for(var message:messages) {
            try {
                if(!queue.getTopic().equals(message.getTopic()) || queue.getQueueId()!=message.getQueueId()
                        || !queue.getBrokerName().equals(message.getBrokerName())) throw new IllegalArgumentException("Unexpected queue");
                inbox.accept(message.getKeys(),message.getBody());
                reader.commit(Map.of(queue,message.getQueueOffset()+1),true); consumed++;
            } catch(Exception | Error failure) {
                try { reader.seek(queue,message.getQueueOffset()); }
                catch(Exception | Error lost) { rewindFailed=true; failure.addSuppressed(lost); }
                throw failure;
            }
        }
        return consumed;
    }

    @Scheduled(fixedDelayString="${commerceflow.flash-sale.delay-ms:1000}",initialDelayString="${commerceflow.flash-sale.delay-ms:1000}")
    public void tick() {
        try { runOnce(); }
        catch(Exception failure) { org.slf4j.LoggerFactory.getLogger(getClass()).warn("Flash-sale work retained; failure={}",failure.getClass().getSimpleName()); }
    }

    @PreDestroy public void close() { reader.shutdown(); transport.close(); }
}
