package dev.commerceflow.trade.messaging;

import org.springframework.transaction.support.TransactionSynchronizationManager;

/** At-least-once publication; intentionally no business consumer or Inbox. */
public final class OutboxRelay {
    @FunctionalInterface public interface Sender { void send(String eventId, byte[] body) throws Exception; }
    public record Result(int claimed, int sent, int retryScheduled, int leaseLost) {}
    private final OutboxStore store;
    private final Sender sender;
    public OutboxRelay(OutboxStore store, Sender sender) { this.store = store; this.sender = sender; }

    public Result runBatch(int limit) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Relay must run outside a business transaction");
        }
        var claims = store.claim(limit);
        int sent = 0, retried = 0, lost = 0;
        for (var claim : claims) {
            try {
                if (!store.owned(claim)) { lost++; continue; }
                sender.send(claim.eventId(), store.envelope(claim));
                if (store.sent(claim)) sent++; else lost++;
            } catch (Exception failure) {
                if (store.retry(claim, failure)) retried++; else lost++;
            }
            // Process death (or injected Error) after send leaves SENDING until lease expiry.
        }
        return new Result(claims.size(), sent, retried, lost);
    }
}
