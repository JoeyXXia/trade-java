package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("database & inventory-saga")
@EnableScheduling
public class InventoryReservationRelay {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryReservationRelay.class);
    private final InventoryReservationSaga saga;
    private final InventoryCommandTransport transport;

    InventoryReservationRelay(InventoryReservationSaga saga, InventoryCommandTransport transport) {
        this.saga = saga;
        this.transport = transport;
    }

    @Scheduled(fixedDelayString = "${commerceflow.inventory.delay-ms:500}",
            initialDelayString = "${commerceflow.inventory.delay-ms:500}")
    public void dispatchOne() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Inventory relay cannot run inside a Trade transaction");
        }
        var command = saga.claim();
        if (command == null) {
            return;
        }
        try (var ignored = MDC.putCloseable("traceId", command.traceId())) {
            dispatch(command);
        }
    }

    private void dispatch(InventoryReservationSaga.Command command) {
        JsonNode outcome;
        try {
            outcome = command.attempt() > 1 ? transport.exchange(command, true) : null;
            if (outcome == null) {
                outcome = transport.exchange(command, false);
            }
            if (outcome == null) {
                throw new IOException("No inventory outcome");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            saga.retry(command, "INVENTORY_INTERRUPTED");
            return;
        } catch (InventoryCommandTransport.HttpFailure failure) {
            saga.retry(command, "INVENTORY_HTTP_" + failure.status);
            return;
        } catch (IOException failure) {
            saga.retry(command, "INVENTORY_RESPONSE_UNKNOWN");
            return;
        }
        try {
            saga.apply(command, outcome);
        } catch (RuntimeException failure) {
            saga.retry(command, "INVENTORY_RESULT_NOT_APPLIED");
        }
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
