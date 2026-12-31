package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("database & inventory-saga")
@EnableScheduling
public class InventoryReservationRelay {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryReservationRelay.class);
    private final InventoryReservationSaga saga;
    private final InventoryCommandTransport transport;
    private final InventoryCallPolicy policy;

    InventoryReservationRelay(InventoryReservationSaga saga, InventoryCommandTransport transport,
                              ObjectProvider<InventoryCallPolicy> policies) {
        this.saga = saga;
        this.transport = transport;
        this.policy = policies.getIfAvailable();
    }

    @Bean(defaultCandidate = false)
    static ThreadPoolTaskScheduler inventoryDispatchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("inventory-dispatch-");
        return scheduler;
    }

    @Scheduled(fixedDelayString = "${commerceflow.inventory.delay-ms:500}",
            initialDelayString = "${commerceflow.inventory.delay-ms:500}", scheduler = "inventoryDispatchScheduler")
    public void dispatchOne() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Inventory relay cannot run inside a Trade transaction");
        }
        var command = saga.claim();
        if (command == null) {
            return;
        }
        try (var ignored = MDC.putCloseable("traceId", dev.commerceflow.trade.identity.TraceIds.safe(command.traceId()))) {
            LOG.info("phase=inventory_dispatch outcome=START purpose={}",command.purpose());
            dispatch(command);
        }
    }

    private void dispatch(InventoryReservationSaga.Command command) {
        JsonNode outcome;
        try {
            outcome = command.attempt() > 1 ? exchange(command, true) : null;
            if (outcome == null) {
                outcome = exchange(command, false);
            }
            if (outcome == null) {
                throw new IOException("No inventory outcome");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            LOG.warn("phase=inventory_dispatch outcome=RETRY cause={}",failure.getClass().getSimpleName());
            saga.retry(command, "INVENTORY_INTERRUPTED");
            return;
        } catch (InventoryCommandTransport.HttpFailure failure) {
            LOG.warn("phase=inventory_dispatch outcome=RETRY cause={}",failure.getClass().getSimpleName());
            saga.retry(command, "INVENTORY_HTTP_" + failure.status);
            return;
        } catch (InventoryCallPolicy.Deferred failure) {
            LOG.warn("phase=inventory_dispatch outcome=RETRY cause={}",failure.getClass().getSimpleName());
            saga.retry(command, failure.reason);
            return;
        } catch (IOException failure) {
            LOG.warn("phase=inventory_dispatch outcome=RETRY cause={}",failure.getClass().getSimpleName());
            saga.retry(command, "INVENTORY_RESPONSE_UNKNOWN");
            return;
        }
        try {
            boolean recorded=saga.apply(command, outcome);
            LOG.info("phase=inventory_dispatch outcome={}",recorded?"RECORDED":"STALE");
        } catch (RuntimeException failure) {
            LOG.warn("phase=inventory_dispatch outcome=RETRY cause={}",failure.getClass().getSimpleName());
            saga.retry(command, "INVENTORY_RESULT_NOT_APPLIED");
        }
    }

    private JsonNode exchange(InventoryReservationSaga.Command command, boolean lookup) throws IOException, InterruptedException {
        return policy == null ? transport.exchange(command, lookup) : policy.exchange(command, lookup);
    }

    JsonNode lookup(InventoryReservationSaga.Command command) throws IOException, InterruptedException {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Inventory observation requires an independent HTTP read");
        }
        return exchange(command, true);
    }

    @Scheduled(fixedDelayString = "${commerceflow.inventory.expiry-delay-ms:60000}",
            initialDelayString = "${commerceflow.inventory.expiry-delay-ms:60000}")
    public void cancelExpired() {
        for (var candidate : saga.expiredOrders()) {
            try {
                saga.expire(candidate);
            } catch (RuntimeException failure) {
                LOG.warn("Inventory reservation expiry retained for retry: order={}, failure={}",
                        candidate.order(), failure.getClass().getSimpleName());
            }
        }
    }

}
