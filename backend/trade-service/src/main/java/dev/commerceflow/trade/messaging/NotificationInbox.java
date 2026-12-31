package dev.commerceflow.trade.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Durable local notification only; no email/SMS and no external effects in this transaction. */
public final class NotificationInbox {
    public static final class VersionGap extends IllegalStateException {
        public VersionGap(){super("Preceding aggregate version not processed");}
    }
    public static final String CONSUMER = "order-notifications-v1";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    public NotificationInbox(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper json) {
        this.jdbc=jdbc; this.json=json; this.tx=new TransactionTemplate(manager);
        jdbc.queryForList("SELECT consumer,event_id,payload_hash FROM notification_inbox LIMIT 0");
        jdbc.queryForList("SELECT order_id,buyer_id,kind FROM order_notification LIMIT 0");
        jdbc.queryForList("SELECT last_version FROM notification_progress LIMIT 0");
    }
    public void accept(String key, byte[] body) throws Exception {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Inbox owns its commit boundary");
        if (body==null || body.length==0 || body.length>60*1024) throw new IllegalArgumentException("Invalid body size");
        var e=json.readTree(body);
        if(e==null || !e.isObject() || key==null || !key.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
            || !e.path("eventId").isTextual() || !key.equals(e.path("eventId").textValue())
            || !e.path("schemaVersion").isInt() || e.path("schemaVersion").intValue()!=1
            || !e.path("aggregateType").asText().equals("ORDER")
            || !e.path("orderId").isTextual() || !e.path("orderId").textValue().matches("[1-9][0-9]{0,18}")
            || !e.path("aggregateId").isTextual() || !e.path("orderId").textValue().equals(e.path("aggregateId").textValue())
            || !e.path("version").isIntegralNumber() || !e.path("version").canConvertToLong() || e.path("version").longValue()<1
            || !e.path("eventType").isTextual() || !Set.of("ORDER_CREATED","ORDER_PAID","ORDER_SHIPPED","ORDER_DELIVERED","REFUND_SUCCEEDED","ORDER_RETURNED").contains(e.path("eventType").textValue())
            || !e.path("traceId").isTextual() || e.path("traceId").textValue().isBlank()
            || !e.path("occurredAt").isTextual()) throw new IllegalArgumentException("Invalid envelope");
        java.time.Instant.parse(e.path("occurredAt").textValue());
        long order=Long.parseLong(e.path("orderId").textValue());
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        String previousTrace=org.slf4j.MDC.get("traceId");
        org.slf4j.MDC.put("traceId",dev.commerceflow.trade.identity.TraceIds.safe(e.path("traceId").asText()));
        try { tx.executeWithoutResult(status -> {
            // Unique-key insertion serializes concurrent duplicates; existing hashes are never replaced.
            jdbc.update("INSERT INTO notification_inbox(consumer,event_id,payload_hash) VALUES (?,?,?) "
                    + "ON DUPLICATE KEY UPDATE event_id=event_id",CONSUMER,key,hash);
            String saved=jdbc.queryForObject("SELECT payload_hash FROM notification_inbox WHERE consumer=? AND event_id=? FOR UPDATE",String.class,CONSUMER,key);
            if(!hash.equals(saved)) throw new IllegalArgumentException("Event identity reused with different body");
            jdbc.update("INSERT INTO notification_progress(consumer,order_id,last_version) VALUES (?,?,0) ON DUPLICATE KEY UPDATE order_id=order_id",CONSUMER,order);
            long previous=jdbc.queryForObject("SELECT last_version FROM notification_progress WHERE consumer=? AND order_id=? FOR UPDATE",Long.class,CONSUMER,order);
            long version=e.path("version").longValue();
            if(version>previous && version-previous>1) throw new VersionGap();
            if(e.path("eventType").textValue().equals("ORDER_PAID")) {
                Long buyer=jdbc.queryForObject("SELECT buyer_id FROM trade_order WHERE id=?",Long.class,order);
                jdbc.update("INSERT INTO order_notification(order_id,buyer_id,kind) VALUES (?,?,'PAYMENT_RECEIVED') "
                        + "ON DUPLICATE KEY UPDATE order_id=order_id",order,buyer);
            }
            jdbc.update("UPDATE notification_progress SET last_version=GREATEST(last_version,?) WHERE consumer=? AND order_id=?",version,CONSUMER,order);
        });
        org.slf4j.LoggerFactory.getLogger(getClass()).info("phase=notification_consume outcome=COMMITTED");
        } finally { if(previousTrace==null) org.slf4j.MDC.remove("traceId");else org.slf4j.MDC.put("traceId",previousTrace); }
    }
}
