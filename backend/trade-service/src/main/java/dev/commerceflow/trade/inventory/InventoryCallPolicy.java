package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.timelimiter.TimeLimiter;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import org.slf4j.MDC;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("database & inventory-saga & inventory-resilience")
final class InventoryCallPolicy {
    private static final String INVENTORY = "inventory";
    private final InventoryCommandTransport transport;
    private final ExecutorService workers = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("inventory-http-", 0).factory());
    private final Bulkhead slots = Bulkhead.of(INVENTORY, BulkheadConfig.custom()
            .maxConcurrentCalls(2).maxWaitDuration(Duration.ZERO).build());
    private final TimeLimiter deadline = TimeLimiter.of(INVENTORY, TimeLimiterConfig.custom()
            .timeoutDuration(Duration.ofMillis(2500)).cancelRunningFuture(true).build());
    private final CircuitBreaker breaker = CircuitBreaker.of(INVENTORY, CircuitBreakerConfig.custom()
            .slidingWindowSize(4).minimumNumberOfCalls(4).failureRateThreshold(50)
            .waitDurationInOpenState(Duration.ofSeconds(5)).permittedNumberOfCallsInHalfOpenState(1)
            .ignoreException(error -> !countsForBreaker(error)).build());
    private final Retry lookupRetry = Retry.of("inventory-receipt", RetryConfig.custom()
            .maxAttempts(2).waitDuration(Duration.ofMillis(100)).retryOnException(InventoryCallPolicy::isTransient)
            .build());

    InventoryCallPolicy(InventoryCommandTransport transport) {
        this.transport = transport;
    }

    JsonNode exchange(InventoryReservationSaga.Command command, boolean lookup) throws IOException, InterruptedException {
        Callable<JsonNode> attempt = () -> breaker.executeCallable(() -> boundedCall(command, lookup));
        try {
            return lookup ? lookupRetry.executeCallable(attempt) : attempt.call();
        } catch (CallNotPermittedException failure) {
            throw new Deferred("INVENTORY_CIRCUIT_OPEN", failure);
        } catch (BulkheadFullException | RejectedExecutionException failure) {
            throw new Deferred("INVENTORY_BULKHEAD_FULL", failure);
        } catch (TimeoutException failure) {
            throw new Deferred("INVENTORY_CALL_DEADLINE", failure);
        } catch (IOException | InterruptedException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("Unknown inventory result", failure);
        }
    }

    private JsonNode boundedCall(InventoryReservationSaga.Command command, boolean lookup) throws Exception {
        FutureTask<JsonNode> task = new FutureTask<>(() -> {
            try (var ignored = MDC.putCloseable("traceId", command.traceId())) {
                return transport.exchange(command, lookup);
            }
        });
        slots.acquirePermission();
        try {
            workers.execute(() -> {
                try {
                    task.run();
                } finally {
                    // A cancelled Future can finish before the HTTP thread actually exits.
                    slots.onComplete();
                }
            });
        } catch (RejectedExecutionException rejected) {
            slots.releasePermission();
            throw rejected;
        }
        try {
            return deadline.executeFutureSupplier(() -> task);
        } catch (InterruptedException interrupted) {
            task.cancel(true);
            throw interrupted;
        }
    }

    private static boolean isTransient(Throwable failure) {
        if (failure instanceof InventoryCommandTransport.HttpFailure http) {
            return http.status == 502 || http.status == 503 || http.status == 504;
        }
        return failure instanceof IOException || failure instanceof TimeoutException;
    }

    private static boolean countsForBreaker(Throwable failure) {
        if (failure instanceof InventoryCommandTransport.HttpFailure http) {
            return http.status == 429 || http.status >= 500;
        }
        return isTransient(failure);
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }

    static final class Deferred extends IOException {
        final String reason;

        Deferred(String reason, Exception cause) {
            super(reason, cause);
            this.reason = reason;
        }
    }
}
