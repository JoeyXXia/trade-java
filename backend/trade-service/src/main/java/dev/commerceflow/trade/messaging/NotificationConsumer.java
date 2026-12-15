package dev.commerceflow.trade.messaging;

import java.util.Map;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;

/** One explicit queue/owner. No rebalance or concurrent poll callers. */
public final class NotificationConsumer implements AutoCloseable {
    private final DefaultLitePullConsumer reader;
    private final MessageQueue queue;
    private final NotificationInbox inbox;
    private boolean rewindFailed;
    private NotificationRecovery recovery;
    public void enableRecovery(NotificationRecovery recovery){this.recovery=java.util.Objects.requireNonNull(recovery);}
    public NotificationConsumer(DefaultLitePullConsumer reader, MessageQueue queue, NotificationInbox inbox) {
        this.reader=reader; this.queue=queue; this.inbox=inbox;
    }
    public void start() throws Exception {
        reader.start();
        try {
            if(!reader.fetchMessageQueues(queue.getTopic()).contains(queue)) throw new IllegalArgumentException("Assigned queue not found");
            reader.assign(java.util.List.of(queue));
        } catch(Exception failure) { reader.shutdown(); throw failure; }
    }
    /** Visible boundary allows a test to drop offset acknowledgement AFTER a real SQL commit. */
    public void process(MessageExt message, Runnable acknowledge) throws Exception {
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Consumer owns SQL commit boundary");
        if(!queue.getTopic().equals(message.getTopic()) || queue.getQueueId()!=message.getQueueId()
            || !queue.getBrokerName().equals(message.getBrokerName())) throw new IllegalArgumentException("Unexpected queue");
        if(recovery!=null && recovery.retained(message)){acknowledge.run();return;}
        try{inbox.accept(message.getKeys(),message.getBody());}
        catch(Exception failure){if(recovery==null)throw failure;recovery.retain(message,failure);}
        acknowledge.run();
    }
    public synchronized int pollOnce() throws Exception {
        if(rewindFailed) throw new IllegalStateException("Queue rewind failed; restart this owner before polling again");
        var messages=new java.util.ArrayList<>(reader.poll(200));
        messages.sort(java.util.Comparator.comparingLong(MessageExt::getQueueOffset));
        int handled=0;
        for(var message:messages) {
            try {
                process(message,()->reader.commit(Map.of(queue,message.getQueueOffset()+1),true));
                handled++;
            } catch(Exception | Error failure) {
                // poll advances the in-memory position: rewind before the next scheduled attempt.
                try { reader.seek(queue,message.getQueueOffset()); }
                catch(Exception | Error seekFailure) { rewindFailed=true;failure.addSuppressed(seekFailure); }
                throw failure;
            }
        }
        return handled;
    }
    @Override public void close(){reader.shutdown();}
}
