package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
@Configuration @Profile("database & payments") @EnableScheduling @Import(dev.commerceflow.trade.reconciliation.ScanConfiguration.class)
public class ClosureSweep {
 private final JdbcTemplate jdbc;private final OrderClosure closure;private final dev.commerceflow.trade.reconciliation.ScanCoordinator scans;
 public ClosureSweep(JdbcTemplate jdbc,OrderClosure closure,dev.commerceflow.trade.reconciliation.ScanCoordinator scans){this.jdbc=jdbc;this.closure=closure;this.scans=scans;}
 @Scheduled(fixedDelayString="${commerceflow.payment.closure-sweep-ms:60000}",initialDelayString="${commerceflow.payment.closure-sweep-ms:60000}")
 public void sweep(){scans.run(dev.commerceflow.trade.reconciliation.ScanCoordinator.Task.CLOSURE,claim->{int attempted=0,errors=0;for(var row:jdbc.queryForList("SELECT id,buyer_id FROM trade_order WHERE state='CLOSING' OR (state='PENDING_PAYMENT' AND created_at<=CURRENT_TIMESTAMP(6)-INTERVAL 15 MINUTE) ORDER BY id LIMIT 50")){
  if(!scans.owned(claim))break;attempted++;
  try{closure.close(((Number)row.get("id")).longValue(),((Number)row.get("buyer_id")).longValue());}catch(RuntimeException ex){errors++;org.slf4j.LoggerFactory.getLogger(ClosureSweep.class).warn("Closure retained for retry: order={}, failure={}",row.get("id"),ex.getClass().getSimpleName());}
 }return new dev.commerceflow.trade.reconciliation.ScanCoordinator.Result(attempted,errors);});}
}
