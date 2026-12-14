package dev.commerceflow.trade.infrastructure;

import dev.commerceflow.trade.messaging.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.consumer.store.ReadOffsetType;
import org.apache.rocketmq.common.message.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NotificationInboxIT {
    static OutboxDatabaseFixture db;
    static NotificationInbox inbox;
    @BeforeAll static void start() throws Exception {
        OutboxRelayIT.start(); db=OutboxRelayIT.db;
        inbox=new NotificationInbox(db.jdbc,db.manager,db.json);
    }
    @AfterAll static void stop(){OutboxRelayIT.stop();}
    @BeforeEach void reset(){db.jdbc.update("DELETE FROM order_notification");db.jdbc.update("DELETE FROM notification_inbox");db.reset();}
    record Event(String id,byte[] body){}
    Event anotherIdentity(Event source) throws Exception {
        String id=UUID.randomUUID().toString();
        var e=(com.fasterxml.jackson.databind.node.ObjectNode)db.json.readTree(source.body());e.put("eventId",id);
        return new Event(id,db.json.writeValueAsBytes(e));
    }
    Event event(long order) throws Exception {
        String id=db.event(order,"ORDER_PAID");
        return new Event(id,db.jdbc.queryForObject("SELECT payload FROM trade_outbox WHERE event_id=?",String.class,id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    int count(String table){return db.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    @Test @Order(1) void explicitProfilesStartTheScheduledConsumer() throws Exception {
        for(String[] profiles:List.of(new String[]{"inbox"},new String[]{"database","messaging"})) {
            try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles(profiles);context.register(InboxConfiguration.class);context.refresh();
                assertTrue(context.getBeansOfType(NotificationConsumer.class).isEmpty());
            }
        }
        try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("database","messaging","inbox");
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("fixture",Map.of(
                "commerceflow.inbox.group",OutboxRelayIT.GROUP,"commerceflow.inbox.broker","day23-broker",
                "commerceflow.inbox.queue-id",0,"commerceflow.inbox.delay-ms",100)));
            context.getBeanFactory().registerSingleton("jdbc",db.jdbc);
            context.getBeanFactory().registerSingleton("manager",db.manager);
            context.getBeanFactory().registerSingleton("json",db.json);
            context.getBeanFactory().registerSingleton("transport",OutboxRelayIT.transport);
            context.register(InboxConfiguration.class);context.refresh();
            var e=event(db.order());OutboxRelayIT.transport.send(e.id(),e.body());
            OutboxDatabaseFixture.await(()->count("order_notification")==1);
            assertEquals(1,count("notification_inbox"));
            System.out.println("DAY24 SCHEDULE explicitProfiles=true realBroker=true notification=1");
        }
    }
    @Test void duplicateEventAndDifferentEventForSameBusinessCreateOneNotification() throws Exception {
        long order=db.order();var e=event(order);
        inbox.accept(e.id(),e.body());inbox.accept(e.id(),e.body());
        var second=anotherIdentity(e);inbox.accept(second.id(),second.body());
        assertEquals(2,count("notification_inbox"));assertEquals(1,count("order_notification"));
        assertEquals(db.buyer,db.jdbc.queryForObject("SELECT buyer_id FROM order_notification",Long.class));
        var changed=db.json.readTree(e.body());((com.fasterxml.jackson.databind.node.ObjectNode)changed).put("traceId","different");
        assertThrows(IllegalArgumentException.class,()->inbox.accept(e.id(),db.json.writeValueAsBytes(changed)));
        assertEquals(2,count("notification_inbox"));assertEquals(1,count("order_notification"));
        System.out.println("DAY24 UNIQUE inboxEvents=2 notifications=1 changedBodyRejected=true");
    }
    @Test void sideEffectFailureRollsBackInboxAndCanRetry() throws Exception {
        var e=event(db.order());
        db.jdbc.execute("ALTER TABLE order_notification ADD CONSTRAINT ck_test_reject CHECK(kind<>'PAYMENT_RECEIVED')");
        try{assertThrows(org.springframework.dao.DataAccessException.class,()->inbox.accept(e.id(),e.body()));}
        finally{db.jdbc.execute("ALTER TABLE order_notification DROP CHECK ck_test_reject");}
        assertEquals(0,count("notification_inbox"));assertEquals(0,count("order_notification"));
        inbox.accept(e.id(),e.body());assertEquals(1,count("notification_inbox"));assertEquals(1,count("order_notification"));
        System.out.println("DAY24 ROLLBACK inbox=0 notification=0 retryBoth=1");
    }
    @Test void concurrentDuplicatesAndBusinessKeysAreSerialized() throws Exception {
        long order=db.order();var a=event(order);var b=anotherIdentity(a);
        try(var pool=Executors.newFixedThreadPool(6)){
            var start=new CountDownLatch(1);var futures=new ArrayList<Future<?>>();
            for(int i=0;i<6;i++){var e=i%2==0?a:b;futures.add(pool.submit(()->{start.await();inbox.accept(e.id(),e.body());return null;}));}
            start.countDown();for(var f:futures)f.get(20,TimeUnit.SECONDS);
        }
        assertEquals(2,count("notification_inbox"));assertEquals(1,count("order_notification"));
        System.out.println("DAY24 CONCURRENT workers=6 inbox=2 notifications=1");
    }
    @Test void invalidIdentityAndOuterTransactionDoNotAcknowledge() throws Exception {
        var e=event(db.order());
        assertThrows(IllegalArgumentException.class,()->inbox.accept(UUID.randomUUID().toString(),e.body()));
        assertThrows(IllegalStateException.class,()->db.tx.executeWithoutResult(s->{try{inbox.accept(e.id(),e.body());}catch(Exception x){throw new IllegalStateException(x);}}));
        assertEquals(0,count("notification_inbox"));assertEquals(0,count("order_notification"));
    }
    DefaultLitePullConsumer reader() throws Exception {
        var r=OutboxRelayIT.transport.consumer(OutboxRelayIT.GROUP);r.start();r.assign(r.fetchMessageQueues(OutboxRelayIT.TOPIC));return r;
    }
    MessageExt receive(DefaultLitePullConsumer r,String id){
        long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        do{for(var m:r.poll(200))if(id.equals(m.getKeys()))return m;}while(System.nanoTime()<deadline);
        throw new AssertionError("Expected real Broker delivery");
    }
    static final class LostAck extends Error{}
    @Test void committedSqlWithoutOffsetAcknowledgementReplaysWithoutExtraEffect() throws Exception {
        var e=event(db.order());MessageExt first;
        var r=reader();
        try{
            for(var q:r.fetchMessageQueues(OutboxRelayIT.TOPIC))r.seekToEnd(q);
            OutboxRelayIT.transport.send(e.id(),e.body());first=receive(r,e.id());
            var q=new MessageQueue(first.getTopic(),first.getBrokerName(),first.getQueueId());
            var worker=new NotificationConsumer(r,q,inbox);
            assertThrows(LostAck.class,()->worker.process(first,()->{throw new LostAck();}));
            assertEquals(1,count("notification_inbox"));assertEquals(1,count("order_notification"));
        }finally{r.shutdown();}
        var replay=reader();
        try{
            var again=receive(replay,e.id());assertEquals(first.getQueueOffset(),again.getQueueOffset());
            assertArrayEquals(first.getBody(),again.getBody());
            var q=new MessageQueue(again.getTopic(),again.getBrokerName(),again.getQueueId());
            new NotificationConsumer(replay,q,inbox).process(again,()->replay.commit(Map.of(q,again.getQueueOffset()+1),true));
            var verifier=reader();
            try{OutboxDatabaseFixture.await(()->verifier.getOffsetStore().readOffset(q,ReadOffsetType.READ_FROM_STORE)==again.getQueueOffset()+1);}
            finally{verifier.shutdown();}
            assertEquals(1,count("notification_inbox"));assertEquals(1,count("order_notification"));
            System.out.println("DAY24 T09 realBrokerReplay=true sameEventId=true sameOffset=true sqlCommittedBeforeLostAck=true notifications=1 brokerOffsetCommitted=true");
        }finally{replay.shutdown();}
    }
    @Test void failedMessageRewindsAndDoesNotSkipLaterOffset() throws Exception {
        var bad=event(db.order());var good=event(db.order());
        var r=reader();
        var q=r.fetchMessageQueues(OutboxRelayIT.TOPIC).iterator().next();
        try{
            r.seekToEnd(q);
            var sent=OutboxRelayIT.transport.send(bad.id(),"{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            OutboxRelayIT.transport.send(good.id(),good.body());
            var worker=new NotificationConsumer(r,q,inbox);
            long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();boolean failed=false;
            do{try{worker.pollOnce();}catch(IllegalArgumentException expected){failed=true;break;}}while(System.nanoTime()<deadline);
            assertTrue(failed);assertEquals(0,count("notification_inbox"));assertEquals(0,count("order_notification"));
            assertTrue(r.getOffsetStore().readOffset(q,ReadOffsetType.READ_FROM_STORE)<=sent.getQueueOffset());
            var redelivery=receive(r,bad.id());assertEquals(sent.getQueueOffset(),redelivery.getQueueOffset());
            assertEquals(0,count("order_notification"));
            System.out.println("DAY24 OFFSET failedMessageReplayed=true laterNotificationAbsent=true noOffsetSkipped=true");
        }finally{r.shutdown();}
    }
}
