package dev.commerceflow.trade.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods = false)
@Profile("database & messaging & relay")
@EnableScheduling
@Import(dev.commerceflow.trade.reconciliation.ScanConfiguration.class)
public class OutboxConfiguration {
    @Bean OutboxStore outboxStore(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json,
                                  @Value("${commerceflow.outbox.lease-seconds:30}") int seconds) {
        return new OutboxStore(jdbc, manager, json, seconds);
    }
    @Bean OutboxRelay outboxRelay(OutboxStore store, RocketMqTransport transport) {
        return new OutboxRelay(store, transport::send);
    }
    @Bean RelayJob relayJob(OutboxRelay relay, dev.commerceflow.trade.reconciliation.ScanCoordinator scans,@Value("${commerceflow.outbox.batch-size:10}") int batch) {
        if (batch < 1 || batch > 20) throw new IllegalArgumentException("Batch must be 1..20");
        return new RelayJob(relay, batch,scans);
    }
    static final class RelayJob {
        private final OutboxRelay relay; private final int batch;private final dev.commerceflow.trade.reconciliation.ScanCoordinator scans;
        RelayJob(OutboxRelay relay, int batch,dev.commerceflow.trade.reconciliation.ScanCoordinator scans) { this.relay = relay; this.batch = batch;this.scans=scans; }
        @Scheduled(fixedDelayString="${commerceflow.outbox.delay-ms:1000}", initialDelayString="${commerceflow.outbox.delay-ms:1000}")
        public void publish() {
            try { scans.run(dev.commerceflow.trade.reconciliation.ScanCoordinator.Task.OUTBOX,claim->{var result=relay.runBatch(batch);return new dev.commerceflow.trade.reconciliation.ScanCoordinator.Result(result.claimed(),result.retryScheduled()+result.leaseLost());}); }
            catch (Exception failure) {
                org.slf4j.LoggerFactory.getLogger(RelayJob.class).warn("Outbox batch retained for lease recovery: failure={}",
                        failure.getClass().getSimpleName());
            }
        }
    }
}
