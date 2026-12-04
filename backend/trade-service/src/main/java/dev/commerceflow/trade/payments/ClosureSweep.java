package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
@Configuration @Profile("database & payments") @EnableScheduling
public class ClosureSweep {
 private final JdbcTemplate jdbc;private final OrderClosure closure;
 public ClosureSweep(JdbcTemplate jdbc,OrderClosure closure){this.jdbc=jdbc;this.closure=closure;}
 @Scheduled(fixedDelayString="${commerceflow.payment.closure-sweep-ms:60000}",initialDelayString="${commerceflow.payment.closure-sweep-ms:60000}")
 public void sweep(){for(var row:jdbc.queryForList("SELECT id,buyer_id FROM trade_order WHERE state='CLOSING' OR (state='PENDING_PAYMENT' AND created_at<=CURRENT_TIMESTAMP(6)-INTERVAL 15 MINUTE) ORDER BY id LIMIT 50")){
  try{closure.close(((Number)row.get("id")).longValue(),((Number)row.get("buyer_id")).longValue());}catch(RuntimeException ex){org.slf4j.LoggerFactory.getLogger(ClosureSweep.class).warn("Closure retained for retry: order={}, failure={}",row.get("id"),ex.getClass().getSimpleName());}
 }}
}
