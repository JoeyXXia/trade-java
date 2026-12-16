package dev.commerceflow.trade.infrastructure;

import dev.commerceflow.trade.messaging.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.consumer.store.ReadOffsetType;
import org.apache.rocketmq.common.message.*;
import org.apache.rocketmq.remoting.exception.RemotingTimeoutException;
import org.apache.rocketmq.remoting.protocol.ResponseCode;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real SQL, Broker and loopback TCP. No mock ACK or forced seek for T09 redelivery. */
class BrokerFailureWindowsIT {
    static OutboxDatabaseFixture db;
    static NotificationInbox inbox;
    static BrokerFaultProxy proxy;
    @BeforeAll static void start() throws Exception {
        OutboxRelayIT.start(true);db=OutboxRelayIT.db;proxy=OutboxRelayIT.faultProxy;
        inbox=new NotificationInbox(db.jdbc,db.manager,db.json);
    }
    @AfterAll static void stop(){OutboxRelayIT.stop();}
    @BeforeEach void reset(){
        proxy.reset();db.jdbc.update("DELETE FROM order_notification");db.jdbc.update("DELETE FROM notification_inbox");
        db.jdbc.update("DELETE FROM notification_progress");db.reset();
    }
    @AfterEach void healthy(){proxy.disarm();proxy.assertHealthy();}
    record Event(String id,byte[] body){}
    Event event(){
        String id=db.tx.execute(status->db.event(db.order(),"ORDER_PAID"));
        byte[] body=db.jdbc.queryForObject("SELECT payload FROM trade_outbox WHERE event_id=?",String.class,id)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return new Event(id,body);
    }
    DefaultLitePullConsumer reader() throws Exception {
        var r=OutboxRelayIT.transport.consumer(OutboxRelayIT.GROUP);
        try{r.start();r.assign(r.fetchMessageQueues(OutboxRelayIT.TOPIC));return r;}
        catch(Exception failure){r.shutdown();throw failure;}
    }
    DefaultLitePullConsumer atEnd() throws Exception {
        var r=reader();try{for(var q:r.fetchMessageQueues(OutboxRelayIT.TOPIC))r.seekToEnd(q);return r;}
        catch(Exception failure){r.shutdown();throw failure;}
    }
    MessageExt receive(DefaultLitePullConsumer r,String key){
        long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        do{for(var m:r.poll(200))if(key.equals(m.getKeys()))return m;}while(System.nanoTime()<deadline);
        throw new AssertionError("Expected fixture delivery from real Broker");
    }
    MessageQueue queue(MessageExt m){return new MessageQueue(m.getTopic(),m.getBrokerName(),m.getQueueId());}
    int count(String table){return db.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    void singleEffect(){
        assertEquals(1,count("notification_inbox"));assertEquals(1,count("order_notification"));
        assertEquals(1L,db.jdbc.queryForObject("SELECT last_version FROM notification_progress",Long.class));
    }
    void brokerOffset(MessageQueue q,long expected) throws Exception {
        // This independent client only queries stored offsets; it never assigns or polls the queue.
        var probe=OutboxRelayIT.transport.consumer(OutboxRelayIT.GROUP);
        try{probe.start();probe.fetchMessageQueues(OutboxRelayIT.TOPIC);
            OutboxDatabaseFixture.await(()->probe.getOffsetStore().readOffset(q,ReadOffsetType.READ_FROM_STORE)==expected);
        }finally{probe.shutdown();}
    }
    void expired(String id) throws Exception {
        OutboxDatabaseFixture.await(()->db.jdbc.queryForObject("SELECT lease_until<=UTC_TIMESTAMP(6) FROM trade_outbox WHERE event_id=?",Boolean.class,id));
    }
    static final class Crash extends Error{}

    @Test void committedOutboxBeforeWireSendRecoversWithOneDelivery() throws Exception {
        var e=event();var r=atEnd();var wireCalls=new AtomicInteger();
        try{
            assertEquals(1,count("trade_order"));assertEquals(1,count("trade_outbox"));
            var crash=new OutboxRelay(db.store,(key,body)->{assertArrayEquals(e.body(),body);throw new Crash();});
            assertThrows(Crash.class,()->crash.runBatch(1));
            assertEquals("SENDING",db.jdbc.queryForObject("SELECT state FROM trade_outbox",String.class));
            assertNull(db.jdbc.queryForObject("SELECT sent_at FROM trade_outbox",java.sql.Timestamp.class));
            assertTrue(r.poll(300).isEmpty());expired(e.id());
            var recovered=new OutboxRelay(db.store,(key,body)->{wireCalls.incrementAndGet();OutboxRelayIT.transport.send(key,body);});
            assertEquals(1,recovered.runBatch(1).sent());var m=receive(r,e.id());assertArrayEquals(e.body(),m.getBody());
            inbox.accept(m.getKeys(),m.getBody());singleEffect();
            assertEquals(1,wireCalls.get());assertEquals(2,db.jdbc.queryForObject("SELECT attempts FROM trade_outbox",Integer.class));
            assertEquals(0,recovered.runBatch(1).claimed());assertTrue(r.poll(300).isEmpty());
            System.out.println("DAY27 T08_BEFORE committedOutbox=true errorBeforeWire=true actualLeaseExpired=true recoveredSent=true wireCalls=1 inbox=1 notification=1");
        }finally{r.shutdown();}
    }
    @Test void sendAcceptedBeforeMarkDuplicatesButConsumerEffectRemainsOne() throws Exception {
        var e=event();var r=atEnd();
        try{
            var crash=new OutboxRelay(db.store,(key,body)->{OutboxRelayIT.transport.send(key,body);throw new Crash();});
            assertThrows(Crash.class,()->crash.runBatch(1));var first=receive(r,e.id());inbox.accept(first.getKeys(),first.getBody());
            singleEffect();assertEquals("SENDING",db.jdbc.queryForObject("SELECT state FROM trade_outbox",String.class));
            expired(e.id());assertEquals(1,new OutboxRelay(db.store,OutboxRelayIT.transport::send).runBatch(1).sent());
            var second=receive(r,e.id());assertArrayEquals(first.getBody(),second.getBody());assertEquals(first.getKeys(),second.getKeys());
            assertTrue(second.getQueueOffset()>first.getQueueOffset());inbox.accept(second.getKeys(),second.getBody());singleEffect();
            assertEquals("SENT",db.jdbc.queryForObject("SELECT state FROM trade_outbox",String.class));
            assertEquals(2,db.jdbc.queryForObject("SELECT attempts FROM trade_outbox",Integer.class));
            System.out.println("DAY27 T08_AFTER sendOkBeforeError=true realLeaseExpired=true distinctBrokerOffsets=true sameBodyAndId=true attempts=2 inbox=1 notification=1");
        }finally{r.shutdown();}
    }
    @Test void productionOnewayCommitRequestDroppedOnTcpReplaysAfterRestart() throws Exception {
        var e=event();MessageExt first;var r=atEnd();
        try{
            OutboxRelayIT.transport.send(e.id(),e.body());first=receive(r,e.id());var q=queue(first);
            // Establish a measured old Broker position before arming the fault.
            r.getOffsetStore().updateConsumeOffsetToBroker(q,first.getQueueOffset(),false);brokerOffset(q,first.getQueueOffset());
            proxy.arm(BrokerFaultProxy.Mode.REQUEST,OutboxRelayIT.GROUP,first.getQueueOffset()+1);
            new NotificationConsumer(r,q,inbox).process(first,()->r.commit(Map.of(q,first.getQueueOffset()+1),true));
            singleEffect();OutboxDatabaseFixture.await(()->proxy.droppedRequests.get()>0);assertEquals(Boolean.TRUE,proxy.observedOneway);
            // Keep the filter armed during shutdown, including any periodic/final offset flush.
        }finally{r.shutdown();}
        OutboxDatabaseFixture.await(proxy::faultConnectionsClosed);
        int dropped=proxy.droppedRequests.get();assertTrue(dropped>0);
        var q=queue(first);brokerOffset(q,first.getQueueOffset());proxy.disarm();
        var fresh=reader();
        try{
            // No seek: restart resumes from the Broker's old stored position.
            var again=receive(fresh,e.id());assertEquals(first.getQueueOffset(),again.getQueueOffset());assertArrayEquals(first.getBody(),again.getBody());
            new NotificationConsumer(fresh,q,inbox).process(again,()->fresh.commit(Map.of(q,again.getQueueOffset()+1),true));
            brokerOffset(q,again.getQueueOffset()+1);singleEffect();
            System.out.println("DAY27 T09_REQUEST tcpDroppedFrames="+dropped+" oneway=true sqlCommitted=true storedOffsetStayedOld=true restartWithoutSeek=true sameOffsetAndBody=true inbox=1 notification=1 finalBrokerOffsetConfirmed=true");
        }finally{fresh.shutdown();}
    }
    @Test void synchronousOffsetResponseDroppedLeavesClientUnknownButBrokerAdvanced() throws Exception {
        var e=event();var r=atEnd();MessageExt first;
        try{
            OutboxRelayIT.transport.send(e.id(),e.body());first=receive(r,e.id());var q=queue(first);
            r.getOffsetStore().updateConsumeOffsetToBroker(q,first.getQueueOffset(),false);brokerOffset(q,first.getQueueOffset());
            proxy.arm(BrokerFaultProxy.Mode.RESPONSE,OutboxRelayIT.GROUP,first.getQueueOffset()+1);
            // Explicit synchronous OffsetStore API for response-loss comparison; production commit uses oneway.
            var uncertain=assertThrows(OffsetFailure.class,()->new NotificationConsumer(r,q,inbox).process(first,()->{
                r.commit(Map.of(q,first.getQueueOffset()+1),false);
                try{r.getOffsetStore().updateConsumeOffsetToBroker(q,first.getQueueOffset()+1,false);}
                catch(Exception failure){throw new OffsetFailure(failure);}
            }));
            assertInstanceOf(RemotingTimeoutException.class,uncertain.getCause());
            // Prove the sync request advanced the Broker BEFORE shutdown could flush the in-memory offset.
            brokerOffset(q,first.getQueueOffset()+1);singleEffect();
        }finally{r.shutdown();}
        assertEquals(Boolean.FALSE,proxy.observedOneway);assertEquals(1,proxy.droppedResponses.get());assertEquals(ResponseCode.SUCCESS,proxy.responseCode);
        proxy.disarm();var q=queue(first);brokerOffset(q,first.getQueueOffset()+1);singleEffect();
        var fresh=reader();try{assertTrue(fresh.poll(500).isEmpty());singleEffect();}finally{fresh.shutdown();}
        System.out.println("DAY27 T09_RESPONSE tcpDroppedSuccessResponse=true synchronousComparison=true clientTimedOut=true sqlCommitted=true brokerOffsetAdvancedBeforeShutdown=true restartNoForcedReplay=true inbox=1 notification=1");
    }
    static final class OffsetFailure extends RuntimeException{OffsetFailure(Exception cause){super(cause);}}
}
