package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
@Component @Profile("database & payments")
public class RefundSweep {
 private final JdbcTemplate jdbc;private final RefundActions actions;
 public RefundSweep(JdbcTemplate jdbc,RefundActions actions){this.jdbc=jdbc;this.actions=actions;}
 @Scheduled(fixedDelayString="${commerceflow.payment.refund-sweep-ms:60000}",initialDelayString="${commerceflow.payment.refund-sweep-ms:60000}")
 public void sweep(){for(var row:jdbc.queryForList("SELECT r.order_id,o.buyer_id FROM trade_refund r JOIN trade_order o ON o.id=r.order_id WHERE r.state='REQUESTED' ORDER BY r.order_id LIMIT 50")){try{actions.request(((Number)row.get("order_id")).longValue(),((Number)row.get("buyer_id")).longValue());}catch(RuntimeException e){org.slf4j.LoggerFactory.getLogger(RefundSweep.class).warn("Refund retained for retry: order={}, failure={}",row.get("order_id"),e.getClass().getSimpleName());}}}
}
