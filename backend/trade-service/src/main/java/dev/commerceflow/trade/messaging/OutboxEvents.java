package dev.commerceflow.trade.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.identity.TraceIds;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Canonical envelope appended only inside the caller's business transaction. */
public final class OutboxEvents {
    private OutboxEvents() {}
    public static void append(JdbcTemplate jdbc, ObjectMapper json, long order, String eventId,
                              String type, Map<String, ?> details) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Outbox append requires the business transaction");
        }
        if (jdbc.update("UPDATE trade_order SET event_version=event_version+1 WHERE id=?", order) != 1) {
            throw new IllegalStateException("Missing event aggregate");
        }
        long version = jdbc.queryForObject("SELECT event_version FROM trade_order WHERE id=?", Long.class, order);
        var body = new TreeMap<String, Object>();
        body.put("eventId", eventId); body.put("schemaVersion", 1); body.put("eventType", type);
        body.put("orderId", Long.toString(order)); body.put("aggregateId", Long.toString(order));
        body.put("aggregateType", "ORDER"); body.put("version", version);
        body.put("occurredAt", Instant.now().toString()); body.put("traceId", TraceIds.current());
        for (var detail : details.entrySet()) {
            if (body.containsKey(detail.getKey())) throw new IllegalArgumentException("Reserved envelope field");
            body.put(detail.getKey(), detail.getValue());
        }
        try {
            String payload = json.writeValueAsString(body);
            jdbc.update("INSERT INTO trade_outbox(event_id,order_id,event_type,schema_version,aggregate_version,payload) VALUES (?,?,?,1,?,?)",
                    eventId, order, type, version, payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode outbox event", failure);
        }
    }
}
