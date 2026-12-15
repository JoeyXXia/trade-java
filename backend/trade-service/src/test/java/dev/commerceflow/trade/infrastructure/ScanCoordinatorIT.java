package dev.commerceflow.trade.infrastructure;
import dev.commerceflow.trade.reconciliation.ScanCoordinator;
import static dev.commerceflow.trade.reconciliation.ScanCoordinator.Task.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class ScanCoordinatorIT {
 static OutboxDatabaseFixture db;
 @BeforeAll static void start() throws Exception {db=new OutboxDatabaseFixture();}
 @AfterAll static void stop(){if(db!=null)db.close();}
 @BeforeEach void reset(){db.jdbc.update("UPDATE scan_task_lease SET token=NULL,lease_until=NULL");db.jdbc.update("DELETE FROM scan_task_run");}
 ScanCoordinator owner(){return new ScanCoordinator(db.jdbc,db.manager,5);}
 @Test void concurrentOwnersGetExactlyOneLiveClaim() throws Exception {
  var a=new ScanCoordinator(db.jdbc,db.manager,30);var b=new ScanCoordinator(db.jdbc,db.manager,30);
  try(var pool=Executors.newFixedThreadPool(2)){
   var barrier=new CyclicBarrier(2);
   var x=pool.submit(()->{barrier.await();return a.claim(CLOSURE);});var y=pool.submit(()->{barrier.await();return b.claim(CLOSURE);});
   var first=x.get(10,TimeUnit.SECONDS);var second=y.get(10,TimeUnit.SECONDS);
   assertEquals(1,(first.isPresent()?1:0)+(second.isPresent()?1:0));
   assertEquals(1,db.jdbc.queryForObject("SELECT COUNT(*) FROM scan_task_run",Integer.class));
  }
  System.out.println("DAY26 CLAIM twoOwners=true liveClaims=1 audits=1");
 }
 @Test void realExpiryRestartAndStaleFinisherCannotOverwriteNewRun() throws Exception {
  var a=owner();var old=a.claim(REFUND).orElseThrow();assertTrue(a.owned(old));
  OutboxDatabaseFixture.await(()->!a.owned(old));
  var b=owner();var current=b.claim(REFUND).orElseThrow();assertNotEquals(old.token(),current.token());
  assertFalse(a.finish(old,new ScanCoordinator.Result(99,0),null));assertTrue(b.owned(current));
  assertEquals("EXPIRED",db.jdbc.queryForObject("SELECT outcome FROM scan_task_run WHERE token=?",String.class,old.token()));
  assertTrue(b.finish(current,new ScanCoordinator.Result(3,1),null));
  assertFalse(a.finish(old,new ScanCoordinator.Result(99,0),new IllegalStateException()));
  assertEquals(3,db.jdbc.queryForObject("SELECT attempted FROM scan_task_run WHERE token=?",Integer.class,current.token()));
  System.out.println("DAY26 RESTART realExpiry=true freshOwner=true staleFinishRejected=true currentAuditPreserved=true");
 }
 @Test void independentTasksAndCallbacksOutsideSqlLocks() {
  var a=owner();var close=a.claim(CLOSURE).orElseThrow();var b=owner();
  assertTrue(b.run(OUTBOX,claim->{
   assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
   db.tx.executeWithoutResult(s->assertEquals(claim.token(),db.jdbc.queryForObject("SELECT token FROM scan_task_lease WHERE task='OUTBOX' FOR UPDATE NOWAIT",String.class)));
   return new ScanCoordinator.Result(2,0);
  }));assertTrue(a.owned(close));
  assertThrows(IllegalStateException.class,()->db.tx.executeWithoutResult(s->a.claim(REFUND)));
  assertEquals("COMPLETED",db.jdbc.queryForObject("SELECT outcome FROM scan_task_run WHERE task='OUTBOX'",String.class));
  System.out.println("DAY26 BOUNDARY independentTasks=true callbackOutsideTx=true leaseRowUnlocked=true outerTransactionRejected=true");
 }
 static class Crash extends Error{}
 @Test void crashLeavesRunAndFreshInstanceRecovers() throws Exception {
  var a=owner();assertThrows(Crash.class,()->a.run(OUTBOX,claim->{throw new Crash();}));
  assertEquals("RUNNING",db.jdbc.queryForObject("SELECT outcome FROM scan_task_run",String.class));
  OutboxDatabaseFixture.await(()->db.jdbc.queryForObject("SELECT lease_until<=UTC_TIMESTAMP(6) FROM scan_task_lease WHERE task='OUTBOX'",Boolean.class));
  assertTrue(owner().run(OUTBOX,claim->new ScanCoordinator.Result(0,0)));
  assertEquals(1,db.jdbc.queryForObject("SELECT COUNT(*) FROM scan_task_run WHERE outcome='EXPIRED'",Integer.class));
  assertEquals(1,db.jdbc.queryForObject("SELECT COUNT(*) FROM scan_task_run WHERE outcome='COMPLETED'",Integer.class));
  System.out.println("DAY26 CRASH errorInjected=true oldRunExpired=true newInstanceCompleted=true");
 }
 @Test void unexpectedFailureIsAuditedWithoutSecretOrInventedCounts() {
  assertTrue(owner().run(REFUND,claim->{throw new IllegalStateException("not-stored-test-detail");}));
  var run=db.jdbc.queryForMap("SELECT outcome,failure_class,counters_known FROM scan_task_run");
  assertEquals("FAILED",run.get("outcome"));assertEquals("IllegalStateException",run.get("failure_class"));
  assertFalse(db.jdbc.queryForObject("SELECT counters_known FROM scan_task_run",Boolean.class));
  assertThrows(IllegalArgumentException.class,()->new ScanCoordinator(db.jdbc,db.manager,4));
  System.out.println("DAY26 AUDIT failedRun=true exceptionClassOnly=true countersUnknown=true");
 }
 @Test void nonUtcSessionKeepsAuditChronologyAndUtcLeaseExpiry() throws Exception {
  try(var connection=java.sql.DriverManager.getConnection(db.mysql.getJdbcUrl(),db.mysql.getUsername(),db.mysql.getPassword())){
   try(var statement=connection.createStatement()){statement.execute("SET SESSION time_zone='+08:00'");}
   var source=new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection,true);
   var jdbc=new org.springframework.jdbc.core.JdbcTemplate(source);
   var manager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(source);
   var first=new ScanCoordinator(jdbc,manager,30);var completed=first.claim(OUTBOX).orElseThrow();
   // Reproduce the previous UTC-expression assignment to a TIMESTAMP on this isolated session.
   jdbc.update("UPDATE scan_task_run SET outcome='COMPLETED',finished_at=UTC_TIMESTAMP(6) WHERE token=?",completed.token());
   long legacy=jdbc.queryForObject("SELECT TIMESTAMPDIFF(SECOND,started_at,finished_at) FROM scan_task_run WHERE token=?",Long.class,completed.token());
   assertTrue(legacy< -28000);
   jdbc.update("UPDATE scan_task_run SET outcome='RUNNING',finished_at=NULL WHERE token=?",completed.token());
   assertTrue(first.finish(completed,new ScanCoordinator.Result(0,0),null));
   assertTrue(jdbc.queryForObject("SELECT finished_at>=started_at FROM scan_task_run WHERE token=?",Boolean.class,completed.token()));
   var oldOwner=new ScanCoordinator(jdbc,manager,5);var old=oldOwner.claim(REFUND).orElseThrow();
   OutboxDatabaseFixture.await(()->!oldOwner.owned(old));
   var fresh=new ScanCoordinator(jdbc,manager,30);var current=fresh.claim(REFUND).orElseThrow();
   assertTrue(jdbc.queryForObject("SELECT finished_at>=started_at FROM scan_task_run WHERE token=? AND outcome='EXPIRED'",Boolean.class,old.token()));
   assertTrue(fresh.finish(current,new ScanCoordinator.Result(0,0),null));
   System.out.println("DAY26 TIMEZONE session=+08:00 legacyDeltaSeconds="+legacy+" completionOrderValid=true expiredOrderValid=true utcLeaseExpiry=true");
  }
 }
}
