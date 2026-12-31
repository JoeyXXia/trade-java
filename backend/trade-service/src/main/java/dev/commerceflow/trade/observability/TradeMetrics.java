package dev.commerceflow.trade.observability;

import io.micrometer.core.instrument.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/** Scraping reads a completed in-memory snapshot, never SQL. Each query has a bounded statement budget. */
@Component
@Profile("database & observability")
@EnableScheduling
public class TradeMetrics {
    private static final List<String> STATES=List.of("RESERVING","RESERVATION_CANCELING","RESERVATION_FAILED",
            "PENDING_PAYMENT","CLOSING","CLOSED","PAID","FULFILLING","SHIPPED","COMPLETED","OTHER");
    private final JdbcTemplate db;
    private final AtomicReference<Map<String,Double>> snapshot=new AtomicReference<>(Map.of());
    private final Counter failures;
    private volatile boolean available;
    private volatile long lastSuccess;

    public TradeMetrics(JdbcTemplate jdbc,MeterRegistry registry) {
        db=new JdbcTemplate(Objects.requireNonNull(jdbc.getDataSource())); db.setQueryTimeout(2);
        failures=registry.counter("commerceflow.snapshot.failures");
        Gauge.builder("commerceflow.snapshot.available",this,x->x.available?1:0).register(registry);
        Gauge.builder("commerceflow.snapshot.age",this,x->x.lastSuccess==0?Double.NaN:(System.nanoTime()-x.lastSuccess)/1e9)
                .baseUnit("seconds").register(registry);
        for(String state:STATES) Gauge.builder("commerceflow.orders",snapshot,x->x.get().getOrDefault("order:"+state,Double.NaN))
                .tag("state",state).register(registry);
        for(String queue:List.of("order_outbox","inventory_saga","flash_sale_outbox","attempt_recovery","notification_retry","notification_dead")) {
            Gauge.builder("commerceflow.backlog",snapshot,x->x.get().getOrDefault(queue,Double.NaN)).tag("queue",queue).register(registry);
            Gauge.builder("commerceflow.backlog.oldest",snapshot,x->x.get().getOrDefault(queue+":age",Double.NaN))
                    .tag("queue",queue).baseUnit("seconds").register(registry);
        }
    }
    @Bean(defaultCandidate=false) static ThreadPoolTaskScheduler metricsSnapshotScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();scheduler.setThreadNamePrefix("metrics-snapshot-");return scheduler;
    }
    @Scheduled(fixedDelayString="${commerceflow.observability.snapshot-delay-ms:5000}",initialDelayString="${commerceflow.observability.snapshot-delay-ms:5000}",scheduler="metricsSnapshotScheduler")
    public synchronized void refresh() {
        try {
            Map<String,Double> next=new HashMap<>();STATES.forEach(s->next.put("order:"+s,0d));
            db.query("SELECT state,COUNT(*) n FROM trade_order GROUP BY state",rs->{
                String state=rs.getString("state");String key="order:"+(STATES.contains(state)?state:"OTHER");
                next.merge(key,rs.getDouble("n"),Double::sum);
            });
            queue(next,"order_outbox","trade_outbox","state IN ('PENDING','SENDING')");
            queue(next,"inventory_saga","inventory_saga_outbox c JOIN trade_order o ON o.id=c.order_id","c.status='PENDING'","o.created_at");
            queue(next,"flash_sale_outbox","flash_sale_order_outbox","state='PENDING'");
            queue(next,"attempt_recovery","purchase_attempt","qualification_held=TRUE AND recovery_next_at IS NOT NULL");
            queue(next,"notification_retry","notification_failure","state IN ('RETRY','PROCESSING')");
            queue(next,"notification_dead","notification_failure","state='DEAD'");
            snapshot.set(Map.copyOf(next));lastSuccess=System.nanoTime();available=true;
        } catch(org.springframework.dao.DataAccessException failure) {
            available=false;snapshot.set(Map.of());failures.increment();
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("phase=metrics_snapshot outcome=UNAVAILABLE");
        }
    }
    private void queue(Map<String,Double> values,String name,String table,String condition) {
        queue(values,name,table,condition,"created_at");
    }
    private void queue(Map<String,Double> values,String name,String table,String condition,String createdAt) {
        // All identifiers/conditions are fixed above; no caller-supplied SQL.
        db.query("SELECT COUNT(*) n,COALESCE(MAX(GREATEST(0,TIMESTAMPDIFF(SECOND,"+createdAt+",NOW()))),0) age FROM "+table+" WHERE "+condition,
                rs->{values.put(name,rs.getDouble("n"));values.put(name+":age",rs.getDouble("age"));});
    }
}
