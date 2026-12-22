package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.node.NullNode;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventoryCallPolicyTest {
    private static final InventoryReservationSaga.Command COMMAND = new InventoryReservationSaga.Command(
            "00000000-0000-0000-0000-000000000001", 1L, 1L, InventoryReservationSaga.Purpose.RESERVE,
            "{}", 1, "lease", "00000000-0000-0000-0000-000000000002");

    @Test
    void retriesOnlyTransientReceiptReadsWithinThePerDispatchBudget() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        var policy = new InventoryCallPolicy((command, lookup) -> {
            assertThat(command).isSameAs(COMMAND);
            if (!lookup) {
                writes.incrementAndGet();
                throw new InventoryCommandTransport.HttpFailure(503);
            }
            return switch (reads.incrementAndGet()) {
                case 1, 2 -> throw new InventoryCommandTransport.HttpFailure(503);
                case 3 -> NullNode.instance;
                default -> throw new InventoryCommandTransport.HttpFailure(401);
            };
        });
        try {
            assertThatThrownBy(() -> policy.exchange(COMMAND, true)).isInstanceOf(InventoryCommandTransport.HttpFailure.class);
            assertThat(reads.get()).isEqualTo(2);
            assertThat(policy.exchange(COMMAND, true)).isSameAs(NullNode.instance);
            assertThatThrownBy(() -> policy.exchange(COMMAND, true)).isInstanceOf(InventoryCommandTransport.HttpFailure.class);
            assertThat(reads.get()).isEqualTo(4);
            assertThatThrownBy(() -> policy.exchange(COMMAND, false)).isInstanceOf(InventoryCommandTransport.HttpFailure.class);
            assertThat(writes.get()).isOne();
            assertThatThrownBy(() -> policy.exchange(COMMAND, false)).hasMessage("INVENTORY_CIRCUIT_OPEN");
            assertThat(writes.get()).isOne();
        } finally {
            policy.stop();
        }
    }

    @Test
    void holdsBothBulkheadSlotsUntilTimedOutWorkersActuallyExit() throws Exception {
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var policy = new InventoryCallPolicy((command, lookup) -> {
            calls.incrementAndGet();
            started.countDown();
            boolean interrupted = false;
            try {
                for (;;) {
                    try {
                        release.await();
                        return NullNode.instance;
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        try (var callers = Executors.newFixedThreadPool(2)) {
            try {
                Runnable timesOut = () -> assertThatThrownBy(() -> policy.exchange(COMMAND, false))
                        .isInstanceOf(InventoryCallPolicy.Deferred.class).hasMessage("INVENTORY_CALL_DEADLINE");
                var first = callers.submit(timesOut);
                var second = callers.submit(timesOut);
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                first.get(6, TimeUnit.SECONDS);
                second.get(6, TimeUnit.SECONDS);
                assertThatThrownBy(() -> policy.exchange(COMMAND, false))
                        .isInstanceOf(InventoryCallPolicy.Deferred.class).hasMessage("INVENTORY_BULKHEAD_FULL");
                assertThat(calls.get()).isEqualTo(2);
            } finally {
                release.countDown();
                policy.stop();
            }
        }
    }
}
