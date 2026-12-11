package dev.commerceflow.trade.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Short SQL transactions only. DB time owns leases and retry eligibility. */
public final class OutboxStore {
    public record Claim(String eventId, long orderId, String type, long version,
                        String payload, String token, int attempt) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final int leaseSeconds;
    private final ObjectMapper json;

    public OutboxStore(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json, int leaseSeconds) {
        if (leaseSeconds < 5 || leaseSeconds > 300) throw new IllegalArgumentException("Lease must be 5..300 seconds");
        this.jdbc = jdbc; this.json = json; this.leaseSeconds = leaseSeconds;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        jdbc.queryForList("SELECT aggregate_version,lease_token,next_attempt_at FROM trade_outbox LIMIT 0");
    }

    public List<Claim> claim(int limit) {
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Batch must be 1..20");
        return tx.execute(status -> {
            var rows = jdbc.queryForList("SELECT event_id,order_id,event_type,aggregate_version,payload,attempts FROM trade_outbox "
                    + "WHERE (state='PENDING' AND next_attempt_at<=UTC_TIMESTAMP(6)) "
                    + "OR (state='SENDING' AND lease_until<=UTC_TIMESTAMP(6)) "
                    + "ORDER BY created_at,event_id LIMIT ? FOR UPDATE SKIP LOCKED", limit);
            var claimed = new ArrayList<Claim>();
            for (var row : rows) {
                String id = row.get("event_id").toString(), token = UUID.randomUUID().toString();
                int attempt = (int) Math.min(Integer.MAX_VALUE, ((Number) row.get("attempts")).longValue() + 1);
                int updated = jdbc.update("UPDATE trade_outbox SET state='SENDING',lease_token=?,"
                        + "lease_until=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND),attempts=?,last_error=NULL WHERE event_id=?",
                        token, leaseSeconds, attempt, id);
                if (updated != 1) throw new IllegalStateException("Claim lost locked row");
                claimed.add(new Claim(id, ((Number) row.get("order_id")).longValue(), row.get("event_type").toString(),
                        ((Number) row.get("aggregate_version")).longValue(), row.get("payload").toString(), token, attempt));
            }
            return List.copyOf(claimed);
        });
    }

    public boolean sent(Claim claim) {
        return jdbc.update("UPDATE trade_outbox SET state='SENT',sent_at=UTC_TIMESTAMP(6),lease_token=NULL,lease_until=NULL,last_error=NULL "
                + "WHERE event_id=? AND state='SENDING' AND lease_token=? AND lease_until>UTC_TIMESTAMP(6)",
                claim.eventId(), claim.token()) == 1;
    }

    public boolean owned(Claim claim) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox WHERE event_id=? AND state='SENDING' "
                + "AND lease_token=? AND lease_until>UTC_TIMESTAMP(6)", Integer.class, claim.eventId(), claim.token()) == 1;
    }

    public boolean retry(Claim claim, Exception failure) {
        long delay = Math.min(300, 1L << Math.min(claim.attempt(), 9));
        String error = failure.getClass().getSimpleName();
        if (error.length() > 64) error = error.substring(0, 64);
        return jdbc.update("UPDATE trade_outbox SET state='PENDING',lease_token=NULL,lease_until=NULL,"
                + "next_attempt_at=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND),last_error=? "
                + "WHERE event_id=? AND state='SENDING' AND lease_token=? AND lease_until>UTC_TIMESTAMP(6)",
                delay, error, claim.eventId(), claim.token()) == 1;
    }

    public byte[] envelope(Claim claim) throws java.io.IOException {
        byte[] body = claim.payload().getBytes(StandardCharsets.UTF_8);
        if (body.length == 0 || body.length > 60 * 1024) throw new IllegalArgumentException("Invalid envelope size");
        var event = json.readTree(body);
        if (event == null || !event.isObject() || !event.path("schemaVersion").isInt()
                || event.path("schemaVersion").intValue() != 1
                || !event.path("version").isIntegralNumber() || !event.path("version").canConvertToLong()
                || event.path("version").longValue() != claim.version() || claim.version() < 1
                || !claim.eventId().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || !Set.of("ORDER_CREATED","ORDER_PAID","REFUND_SUCCEEDED","ORDER_SHIPPED","ORDER_DELIVERED","ORDER_RETURNED").contains(claim.type())) {
            throw new IllegalArgumentException("Invalid envelope metadata");
        }
        for (var field : Map.of("eventId", claim.eventId(), "eventType", claim.type(),
                "orderId", Long.toString(claim.orderId()), "aggregateId", Long.toString(claim.orderId()),
                "aggregateType", "ORDER").entrySet()) {
            if (!event.path(field.getKey()).isTextual() || !field.getValue().equals(event.path(field.getKey()).textValue())) {
                throw new IllegalArgumentException("Envelope differs from ledger");
            }
        }
        if (!event.path("traceId").isTextual() || event.path("traceId").textValue().isBlank()
                || !event.path("occurredAt").isTextual()) throw new IllegalArgumentException("Invalid envelope trace/time");
        Instant.parse(event.path("occurredAt").textValue());
        return body;
    }
}
