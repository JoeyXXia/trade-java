package dev.commerceflow.trade.reconciliation;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;

/** Task-level lease only. In-flight remote calls still rely on business idempotency. */
public final class ScanCoordinator {
    public enum Task {CLOSURE,REFUND,OUTBOX}
    public record Claim(Task task,String token){}
    public record Result(int attempted,int errors){public Result{if(attempted<0 || errors<0 || errors>attempted)throw new IllegalArgumentException("Invalid scan counters");}}
    @FunctionalInterface public interface Work {Result run(Claim claim) throws Exception;}
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final int seconds;
    private final String owner=UUID.randomUUID().toString();
    public ScanCoordinator(JdbcTemplate jdbc,PlatformTransactionManager manager,int seconds){
        if(seconds<5||seconds>300)throw new IllegalArgumentException("Scan lease must be 5..300 seconds");
        this.jdbc=jdbc;this.seconds=seconds;tx=new TransactionTemplate(manager);tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        jdbc.queryForList("SELECT token,lease_until FROM scan_task_lease LIMIT 0");
        jdbc.queryForList("SELECT outcome,counters_known FROM scan_task_run LIMIT 0");
        if(jdbc.queryForObject("SELECT COUNT(*) FROM scan_task_lease WHERE task IN ('CLOSURE','REFUND','OUTBOX')",Integer.class)!=3)throw new IllegalStateException("Explicit scan task migration required");
    }
    private void outside(){if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Scan must run outside business transaction");}
    public Optional<Claim> claim(Task task){
        outside();return tx.execute(s->{
            var rows=jdbc.queryForList("SELECT token FROM scan_task_lease WHERE task=? AND (token IS NULL OR lease_until<=UTC_TIMESTAMP(6)) FOR UPDATE SKIP LOCKED",task.name());
            if(rows.isEmpty())return Optional.empty();
            Object old=rows.getFirst().get("token");
            if(old!=null)jdbc.update("UPDATE scan_task_run SET outcome='EXPIRED',finished_at=CURRENT_TIMESTAMP(6) WHERE token=? AND outcome='RUNNING'",old);
            String token=UUID.randomUUID().toString();
            jdbc.update("UPDATE scan_task_lease SET token=?,lease_until=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL ? SECOND) WHERE task=?",token,seconds,task.name());
            jdbc.update("INSERT INTO scan_task_run(token,task,owner_id) VALUES (?,?,?)",token,task.name(),owner);
            return Optional.of(new Claim(task,token));
        });
    }
    public boolean owned(Claim claim){return jdbc.queryForObject("SELECT COUNT(*) FROM scan_task_lease WHERE task=? AND token=? AND lease_until>UTC_TIMESTAMP(6)",Integer.class,claim.task().name(),claim.token())==1;}
    public boolean finish(Claim claim,Result result,Exception failure){
        outside();return tx.execute(s->{
            if(jdbc.update("UPDATE scan_task_lease SET token=NULL,lease_until=NULL WHERE task=? AND token=? AND lease_until>UTC_TIMESTAMP(6)",claim.task().name(),claim.token())!=1)return false;
            String error=failure==null?null:failure.getClass().getSimpleName();if(error!=null&&error.length()>64)error=error.substring(0,64);
            if(jdbc.update("UPDATE scan_task_run SET outcome=?,finished_at=CURRENT_TIMESTAMP(6),attempted=?,errors=?,counters_known=?,failure_class=? WHERE token=? AND outcome='RUNNING'",
                failure==null?"COMPLETED":"FAILED",result.attempted(),result.errors(),failure==null,error,claim.token())!=1)throw new IllegalStateException("Scan audit missing");
            return true;
        });
    }
    public boolean run(Task task,Work work){
        var next=claim(task);if(next.isEmpty())return false;var claim=next.get();
        Result result=new Result(0,0);Exception failed=null;
        try{result=work.run(claim);}catch(Exception failure){failed=failure;}
        finish(claim,result,failed);return true;
        // An Error/process death deliberately leaves a leased RUNNING audit for restart recovery.
    }
}
