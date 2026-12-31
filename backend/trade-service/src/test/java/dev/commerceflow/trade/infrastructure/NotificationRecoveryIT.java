package dev.commerceflow.trade.infrastructure;

import dev.commerceflow.trade.messaging.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.apache.rocketmq.common.message.*;
import org.apache.rocketmq.client.consumer.store.ReadOffsetType;
import static org.junit.jupiter.api.Assertions.*;

class NotificationRecoveryIT {
    static OutboxDatabaseFixture db;static NotificationInbox inbox;static NotificationRecovery recovery;
    @BeforeAll static void start() throws Exception {OutboxRelayIT.start();db=OutboxRelayIT.db;inbox=new NotificationInbox(db.jdbc,db.manager,db.json);recovery=new NotificationRecovery(db.jdbc,db.manager,inbox);}
    @AfterAll static void stop(){OutboxRelayIT.stop();}
    @BeforeEach void reset(){
        for(String table:List.of("notification_replay_audit","notification_failure","notification_progress","order_notification","notification_inbox"))db.jdbc.update("DELETE FROM "+table);db.reset();
    }
    byte[] body(String id){return db.jdbc.queryForObject("SELECT payload FROM trade_outbox WHERE event_id=?",String.class,id).getBytes(java.nio.charset.StandardCharsets.UTF_8);}
    MessageExt message(String id,byte[] body){var m=new MessageExt();m.setTopic(OutboxRelayIT.TOPIC);m.setBrokerName("day23-broker");m.setQueueId(0);m.setQueueOffset(0);m.setKeys(id);m.setBody(body);return m;}
    long failureId(){return db.jdbc.queryForObject("SELECT id FROM notification_failure LIMIT 1",Long.class);}
    String state(){return db.jdbc.queryForObject("SELECT state FROM notification_failure LIMIT 1",String.class);}
    int count(String table){return db.jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);}
    void due() throws Exception {OutboxDatabaseFixture.await(()->db.jdbc.queryForObject("SELECT next_attempt_at<=UTC_TIMESTAMP(6) FROM notification_failure LIMIT 1",Boolean.class));}
    @Test void versionGapDefersThenRecoversWithoutRegressingClosedOrder() throws Exception {
        long order=db.order();String created=db.event(order,"ORDER_CREATED"),paid=db.event(order,"ORDER_PAID");
        db.jdbc.update("UPDATE trade_order SET state='CLOSED' WHERE id=?",order);
        assertThrows(NotificationInbox.VersionGap.class,()->inbox.accept(paid,body(paid)));
        recovery.retain(message(paid,body(paid)),new NotificationInbox.VersionGap());
        assertEquals(0,count("notification_inbox"));
        inbox.accept(created,body(created));due();assertEquals(1,recovery.runDue());assertEquals("DONE",state());
        inbox.accept(created,body(created));
        assertEquals(2L,db.jdbc.queryForObject("SELECT last_version FROM notification_progress",Long.class));
        assertEquals("CLOSED",db.jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,order));
        assertEquals(1,count("order_notification"));
        System.out.println("DAY25 ORDER gapRetained=true originalIdentityRecovered=true watermark=2 staleVersionNoRegression=true closedOrderUnchanged=true");
    }
    @Test void poisonHasFiniteAttemptsAndDoesNotRunAgain() throws Exception {
        recovery.retain(message(UUID.randomUUID().toString(),"{}".getBytes()),new IllegalArgumentException());
        due();assertEquals(1,recovery.runDue());due();assertEquals(1,recovery.runDue());
        assertEquals("DEAD",state());assertEquals(3,db.jdbc.queryForObject("SELECT attempts FROM notification_failure",Integer.class));
        assertEquals(0,recovery.runDue());assertEquals(1,recovery.dead().size());assertFalse(recovery.dead().getFirst().containsKey("body"));
        System.out.println("DAY25 POISON attempts=3 dead=true laterAutomaticAttempts=0 metadataOnly=true");
    }
    @Test void realBrokerDeadLetterReplayKeepsIdentityAndSingleBusinessEffect() throws Exception {
        var reader=OutboxRelayIT.transport.consumer(OutboxRelayIT.GROUP);reader.start();var queue=reader.fetchMessageQueues(OutboxRelayIT.TOPIC).iterator().next();reader.assign(List.of(queue));reader.seekToEnd(queue);
        long order=db.order();String id=db.event(order,"ORDER_PAID");byte[] raw=body(id);
        long originalOffset=-1;
        db.jdbc.execute("ALTER TABLE order_notification ADD CONSTRAINT ck_day25_reject CHECK(kind<>'PAYMENT_RECEIVED')");
        try {
            var worker=new NotificationConsumer(reader,queue,inbox);worker.enableRecovery(recovery);
            var sent=OutboxRelayIT.transport.send(id,raw);
            originalOffset=sent.getQueueOffset();
            OutboxDatabaseFixture.await(()->{try{worker.pollOnce();return count("notification_failure")==1;}catch(Exception e){throw new RuntimeException(e);}});
            var verifier=OutboxRelayIT.transport.consumer(OutboxRelayIT.GROUP);verifier.start();verifier.assign(List.of(queue));
            try{OutboxDatabaseFixture.await(()->verifier.getOffsetStore().readOffset(queue,ReadOffsetType.READ_FROM_STORE)==sent.getQueueOffset()+1);}finally{verifier.shutdown();}
            assertEquals(0,count("notification_inbox"));due();recovery.runDue();due();recovery.runDue();assertEquals("DEAD",state());
        }finally{db.jdbc.execute("ALTER TABLE order_notification DROP CHECK ck_day25_reject");reader.shutdown();}
        // Explicit seek models an old delivery returning after durable handoff (including lost ACK).
        var duplicate=OutboxRelayIT.transport.consumer(OutboxRelayIT.GROUP);
        try{
            // Assign and pause BEFORE start: no background pull may race the test's initial rewind.
            // Keep the real original broker offset, production poll budgets and the existing15s assertion.
            duplicate.assign(List.of(queue));duplicate.pause(List.of(queue));duplicate.start();
            assertTrue(duplicate.fetchMessageQueues(OutboxRelayIT.TOPIC).contains(queue));
            duplicate.seek(queue,originalOffset);duplicate.resume(List.of(queue));
            var worker=new NotificationConsumer(duplicate,queue,inbox);worker.enableRecovery(recovery);
            OutboxDatabaseFixture.await(()->{try{return worker.pollOnce()>0;}catch(Exception e){throw new RuntimeException(e);}});
            assertEquals("DEAD",state());assertEquals(0,count("notification_inbox"));assertEquals(0,count("order_notification"));
        }finally{duplicate.shutdown();}
        long failure=failureId();String request=UUID.randomUUID().toString();
        assertEquals("RETRY",recovery.replay(failure,db.buyer,request,"test environment restored"));
        assertEquals("RETRY",recovery.replay(failure,db.buyer,request,"test environment restored"));
        assertEquals(1,count("notification_replay_audit"));assertEquals(1,recovery.runDue());assertEquals("DONE",state());
        assertEquals("DONE",recovery.replay(failure,db.buyer,request,"test environment restored"));
        inbox.accept(id,raw);assertEquals(1,count("notification_inbox"));assertEquals(1,count("order_notification"));
        assertArrayEquals(raw,db.jdbc.queryForObject("SELECT body FROM notification_failure",byte[].class));
        System.out.println("DAY25 T09 realBroker=true failedSqlRetainedBeforeOffset=true retainedRedeliveryCannotBypassDead=true deadLetterReplayed=true originalBodyAndId=true audit=1 notifications=1");
    }
    @Test void expiredClaimRecoversWithoutRepeatingSideEffect() throws Exception {
        String id=db.event(db.order(),"ORDER_PAID");recovery.retain(message(id,body(id)),new IllegalStateException());
        db.jdbc.update("UPDATE notification_failure SET state='PROCESSING',attempts=2,lease_token=?,lease_until=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND)",UUID.randomUUID().toString());
        assertEquals(1,recovery.runDue());assertEquals("DONE",state());assertEquals(1,count("order_notification"));
        assertEquals(0,recovery.runDue());
    }
    @Test void upgradePreservesLegacyInboxAndBootstrapsMappedWatermark() throws Exception {
        try(var legacy=new OutboxDatabaseFixture("16")){
            var row=legacy.jdbc.queryForMap("SELECT order_id,event_id,aggregate_version FROM trade_outbox ORDER BY aggregate_version DESC LIMIT 1");
            legacy.jdbc.update("INSERT INTO notification_inbox(consumer,event_id,payload_hash) VALUES (?,?,?)",NotificationInbox.CONSUMER,row.get("event_id"),"0".repeat(64));
            org.flywaydb.core.Flyway.configure().dataSource(legacy.mysql.getJdbcUrl(),legacy.mysql.getUsername(),legacy.mysql.getPassword()).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
            assertEquals(6L,legacy.jdbc.queryForObject("SELECT last_version FROM notification_progress WHERE consumer=? AND order_id=?",Long.class,NotificationInbox.CONSUMER,row.get("order_id")));
            assertEquals(1,legacy.jdbc.queryForObject("SELECT COUNT(*) FROM notification_inbox",Integer.class));
            System.out.println("DAY25 MIGRATION legacyInboxPreserved=true mappedWatermark=6 noHistoricalContinuityClaim=true");
        }
    }
    static class Crash extends Error{}
    @Test void replayAuditFailureRollsBackAndManualBudgetIsBounded() throws Exception {
        String id=db.event(db.order(),"ORDER_PAID");recovery.retain(message(id,body(id)),new IllegalStateException());
        db.jdbc.update("UPDATE notification_failure SET state='DEAD',attempts=3");
        assertThrows(org.springframework.dao.DataAccessException.class,()->recovery.replay(failureId(),-1,UUID.randomUUID().toString(),"invalid actor fixture"));
        assertEquals("DEAD",state());assertEquals(0,count("notification_replay_audit"));
        db.jdbc.update("UPDATE notification_failure SET replay_count=3");
        assertThrows(IllegalStateException.class,()->recovery.replay(failureId(),db.buyer,UUID.randomUUID().toString(),"manual budget exhausted"));
        assertEquals("DEAD",state());assertEquals(0,count("notification_replay_audit"));
        System.out.println("DAY25 AUDIT failedAuditRollsBack=true replayBudget3Enforced=true");
    }
    @Test void sqlCommitBeforeRecoveryMarkCrashIsIdempotentAfterRealLeaseExpiry() throws Exception {
        String id=db.event(db.order(),"ORDER_PAID");recovery.retain(message(id,body(id)),new IllegalStateException());due();
        var crash=new NotificationRecovery(db.jdbc,db.manager,(key,raw)->{inbox.accept(key,raw);throw new Crash();});
        assertThrows(Crash.class,crash::runDue);assertEquals("PROCESSING",state());assertEquals(1,count("order_notification"));
        long deadline=System.nanoTime()+java.time.Duration.ofSeconds(45).toNanos();
        while(!db.jdbc.queryForObject("SELECT lease_until<=UTC_TIMESTAMP(6) FROM notification_failure",Boolean.class)){
            if(System.nanoTime()>deadline)fail("Lease did not expire");Thread.sleep(50);
        }
        assertEquals(1,recovery.runDue());assertEquals("DONE",state());assertEquals(1,count("order_notification"));assertEquals(1,count("notification_inbox"));
        System.out.println("DAY25 CRASH realSqlCommitted=true markLost=true realLeaseExpired=true recovered=true notification=1");
    }
    @Test void adminMethodGuardAndReplayAuditAreEnforced() throws Exception {
        recovery.retain(message(UUID.randomUUID().toString(),new byte[0]),new IllegalArgumentException());
        try(var context=new org.springframework.context.annotation.AnnotationConfigApplicationContext()){
            context.getEnvironment().setActiveProfiles("database","messaging","inbox");
            context.register(SecurityConfig.class);context.getBeanFactory().registerSingleton("recovery",recovery);context.register(NotificationRecoveryController.class);context.refresh();
            var api=context.getBean(NotificationRecoveryController.class);
            var security=org.springframework.security.core.context.SecurityContextHolder.getContext();
            security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("buyer","",List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_BUYER"))));
            assertThrows(org.springframework.security.access.AccessDeniedException.class,api::dead);
            security.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("admin","",List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));
            assertEquals(1,api.dead().size());
            assertThrows(IllegalStateException.class,()->recovery.replay(failureId(),db.buyer,UUID.randomUUID().toString(),"unreplayable empty payload"));
        }finally{org.springframework.security.core.context.SecurityContextHolder.clearContext();}
        assertEquals(0,count("notification_replay_audit"));
        System.out.println("DAY25 AUTH buyerDenied=true adminMetadataAllowed=true unusableBodyCannotReplay=true");
    }
    @org.springframework.context.annotation.Configuration(proxyBeanMethods=false)
    @org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
    static class SecurityConfig {}
}
