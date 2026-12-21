package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.sql.Timestamp;
import java.time.Instant;
import dev.commerceflow.trade.messaging.OutboxEvents;
import dev.commerceflow.trade.identity.TraceIds;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import dev.commerceflow.trade.catalog.CatalogTypes.Missing;
import dev.commerceflow.trade.payments.PaymentTypes.Conflict;

@Component
@Profile("database")
public class InventoryReservationSaga {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final boolean enabled;

    public InventoryReservationSaga(JdbcTemplate jdbc, ObjectMapper json, Environment environment,
                                    @Value("${commerceflow.inventory.pilot-enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.json = json;
        this.enabled = enabled;
        boolean relayActive = environment.acceptsProfiles(Profiles.of("inventory-saga"));
        if (enabled && (!relayActive
                || !jdbc.queryForList("SELECT sku_id FROM inventory_stock LIMIT 1", Long.class).isEmpty()
                || !jdbc.queryForList("SELECT order_id FROM inventory_reservation LIMIT 1", Long.class).isEmpty())) {
            throw new IllegalStateException("Remote inventory requires the relay profile and empty local inventory");
        }
        if (!enabled && !jdbc.queryForList("SELECT order_id FROM inventory_saga_outbox LIMIT 1", Long.class).isEmpty()) {
            throw new IllegalStateException("Trade already has remote inventory orders; keep remote mode and the relay active");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueReserve(long order, long buyer, List<OrderInventory.Line> lines) {
        var items = lines.stream().map(line -> Map.of("skuId", Long.toString(line.skuId()), "quantity", line.quantity())).toList();
        enqueue(order, buyer, Purpose.RESERVE, 1, Map.of("lines", items), Map.of(), null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void cancelBeforePayment(long order, long buyer) {
        var states = jdbc.queryForList("SELECT state FROM trade_order WHERE id=? AND buyer_id=? FOR UPDATE",
                String.class, order, buyer);
        if (states.isEmpty()) {
            throw new Missing();
        }
        if (!remote(order)) {
            throw new Conflict("ORDER_NOT_RESERVING");
        }
        switch (states.getFirst()) {
            case "CLOSED", "RESERVATION_FAILED", "RESERVATION_CANCELING" -> { return; }
            case "RESERVING", "PENDING_PAYMENT" -> {
                if (!jdbc.queryForList("SELECT order_id FROM trade_payment_attempt WHERE order_id=? FOR UPDATE",
                        Long.class, order).isEmpty()) {
                    throw new Conflict("INVENTORY_CANCEL_REQUIRES_PAYMENT_ARBITRATION");
                }
                jdbc.update("UPDATE trade_order SET state='RESERVATION_CANCELING' WHERE id=?", order);
                enqueueEffect(order, buyer, Purpose.CANCEL, Map.of("reason", "RESERVATION_CANCELED"), Map.of(), null);
            }
            default -> throw new Conflict("ORDER_NOT_RESERVING");
        }
    }

    record ExpiredOrder(long order, long buyer) {}

    List<ExpiredOrder> expiredOrders() {
        return jdbc.query("""
                SELECT id,buyer_id FROM trade_order WHERE state='RESERVING'
                  AND created_at<=TIMESTAMPADD(MINUTE,-15,CURRENT_TIMESTAMP(6))
                ORDER BY created_at,id LIMIT 50
                """, (row, index) -> new ExpiredOrder(row.getLong(1), row.getLong(2)));
    }

    @Transactional
    public void expire(ExpiredOrder candidate) {
        jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, candidate.buyer());
        if (!jdbc.queryForList("""
                SELECT id FROM trade_order WHERE id=? AND buyer_id=? AND state='RESERVING'
                  AND created_at<=TIMESTAMPADD(MINUTE,-15,CURRENT_TIMESTAMP(6)) FOR UPDATE
                """, Long.class, candidate.order(), candidate.buyer()).isEmpty()) {
            cancelBeforePayment(candidate.order(), candidate.buyer());
        }
    }

    public boolean remote(long order) {
        return !jdbc.queryForList("SELECT command_id FROM inventory_saga_outbox WHERE order_id=? AND purpose='RESERVE' FOR UPDATE",
                String.class, order).isEmpty();
    }

    public boolean heldForPayment(long order) {
        var entries = jdbc.queryForList("""
                SELECT purpose,status FROM inventory_saga_outbox WHERE order_id=?
                AND purpose IN ('RESERVE','CANCEL','CLOSE') FOR UPDATE
                """, order);
        return entries.size() == 1 && "RESERVE".equals(entries.getFirst().get("purpose"))
                && "APPLIED".equals(entries.getFirst().get("status"));
    }

    public boolean unresolvedShipment(long order) {
        return !jdbc.queryForList("""
                SELECT command_id FROM inventory_saga_outbox WHERE order_id=? AND purpose='SHIP' AND status<>'APPLIED' FOR UPDATE
                """, String.class, order).isEmpty();
    }

    public enum Purpose {
        RESERVE("RESERVE"), CANCEL("RELEASE"), CLOSE("RELEASE"), REFUND("RELEASE"), SHIP("SHIP"), RETURN("RETURN");

        final String kind;

        Purpose(String kind) {
            this.kind = kind;
        }
    }

    /** The caller holds the buyer and order locks while creating or comparing a business command. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueEffect(long order, long buyer, Purpose purpose, Map<String, ?> details,
                              Map<String, ?> context, String sourceEvent) {
        var prior = jdbc.queryForList("""
                SELECT local_context,source_event_id FROM inventory_saga_outbox WHERE order_id=? AND purpose=? FOR UPDATE
                """, order, purpose.name());
        if (!prior.isEmpty()) {
            var saved = prior.getFirst();
            if (!decode((String) saved.get("local_context")).equals(json.valueToTree(context))
                    || !java.util.Objects.equals(sourceEvent, saved.get("source_event_id"))) {
                throw new Conflict("INVENTORY_COMMAND_CONFLICT");
            }
            return;
        }
        long version = jdbc.queryForObject("SELECT COALESCE(MAX(operation_version),0) FROM inventory_saga_outbox WHERE order_id=?",
                Long.class, order);
        try {
            enqueue(order, buyer, purpose, Math.incrementExact(version), details, context, sourceEvent);
        } catch (DuplicateKeyException failure) {
            throw new Conflict("INVENTORY_COMMAND_CONFLICT");
        }
    }

    private void enqueue(long order, long buyer, Purpose purpose, long version, Map<String, ?> details,
                         Map<String, ?> context, String sourceEvent) {
        var id = UUID.randomUUID().toString();
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("schemaVersion", 1);
        payload.put("commandId", id);
        payload.put("orderId", Long.toString(order));
        payload.put("buyerId", Long.toString(buyer));
        payload.put("operationVersion", Long.toString(version));
        payload.putAll(details);
        jdbc.update("""
                INSERT INTO inventory_saga_outbox(command_id,order_id,operation_version,kind,purpose,payload,local_context,source_event_id,trace_id)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, order, version, purpose.kind, purpose.name(), encode(payload), encode(context), sourceEvent, TraceIds.current());
    }

    record Command(String id, long order, long version, Purpose purpose, String payload, int attempt, String lease,
                   String traceId) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Command claim() {
        var rows = jdbc.query("""
                SELECT command_id,order_id,operation_version,purpose,payload,attempts,trace_id
                FROM inventory_saga_outbox WHERE status='PENDING' AND next_attempt_at<=CURRENT_TIMESTAMP(6)
                  AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(6))
                ORDER BY next_attempt_at,command_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (row, index) -> new Command(row.getString(1), row.getLong(2), row.getLong(3), Purpose.valueOf(row.getString(4)),
                row.getString(5), Math.min(row.getInt(6), Integer.MAX_VALUE - 1) + 1, UUID.randomUUID().toString(),
                row.getString(7)));
        if (rows.isEmpty()) {
            return null;
        }
        var command = rows.getFirst();
        jdbc.update("""
                UPDATE inventory_saga_outbox SET lease_token=?,lease_until=TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP(6)),
                  attempts=? WHERE command_id=?
                """, command.lease(), command.attempt(), command.id());
        return command;
    }

    @Transactional
    public void retry(Command command, String error) {
        jdbc.update("""
                UPDATE inventory_saga_outbox SET lease_token=NULL,lease_until=NULL,last_error=?,
                  next_attempt_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6))
                WHERE command_id=? AND lease_token=?
                """, error, Math.min(60, 1 << Math.min(command.attempt(), 6)), command.id(), command.lease());
    }

    @Transactional
    public boolean apply(Command command, JsonNode outcome) {
        var order = command.order();
        var buyer = jdbc.queryForObject("SELECT buyer_id FROM trade_order WHERE id=?", Long.class, order);
        jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, buyer);
        var orderState = jdbc.queryForObject("SELECT state FROM trade_order WHERE id=? FOR UPDATE", String.class, order);
        var contexts = jdbc.queryForList("""
                SELECT local_context FROM inventory_saga_outbox
                WHERE command_id=? AND status='PENDING' AND lease_token=? AND lease_until>CURRENT_TIMESTAMP(6)
                FOR UPDATE
                """, String.class, command.id(), command.lease());
        if (contexts.isEmpty()) {
            return false;
        }
        var result = validateResult(command, outcome);
        if (command.purpose() == Purpose.RESERVE && orderState.equals("RESERVING")) {
            if (result.accepted()) {
                jdbc.update("UPDATE trade_order SET state='PENDING_PAYMENT' WHERE id=?", order);
                String payable = jdbc.queryForObject("SELECT payable_cents FROM price_snapshot WHERE order_id=?",
                        String.class, order);
                OutboxEvents.append(jdbc, json, order, eventId(), "ORDER_CREATED", Map.of("currency","CNY","payableCents",payable));
            } else {
                releaseCoupon(order, buyer);
                jdbc.update("UPDATE trade_order SET state='RESERVATION_FAILED' WHERE id=?", order);
            }
        }
        if (command.purpose() != Purpose.RESERVE && result.accepted()) {
            applyEffect(command.purpose(), order, buyer, orderState, decode(contexts.getFirst()));
        }
        jdbc.update("""
                UPDATE inventory_saga_outbox SET status=?,result_event_id=?,result=?,
                  last_error=?,lease_token=NULL,lease_until=NULL WHERE command_id=?
                """, result.accepted() ? "APPLIED" : "REJECTED", result.eventId(), encode(outcome),
                result.code(), command.id());
        return true;
    }

    private void applyEffect(Purpose purpose, long order, long buyer, String orderState, JsonNode context) {
        switch (purpose) {
            case CANCEL, CLOSE -> {
                require(orderState.equals(purpose == Purpose.CANCEL ? "RESERVATION_CANCELING" : "CLOSING"));
                releaseCoupon(order, buyer);
                require(jdbc.update("UPDATE trade_order SET state='CLOSED' WHERE id=?", order) == 1);
            }
            case REFUND -> {
                require(orderState.equals("PAID"));
                require(jdbc.update("""
                        UPDATE trade_refund SET state='SUCCEEDED',event_id=?,payload_hash=?,refunded_at=?
                        WHERE order_id=? AND state='REQUESTED' AND return_state='NOT_REQUIRED'
                        """, context.path("eventId").textValue(), context.path("hash").textValue(),
                        Timestamp.from(Instant.parse(context.path("refundedAt").textValue())), order) == 1);
                OutboxEvents.append(jdbc, json, order, eventId(), "REFUND_SUCCEEDED",
                        Map.of("refundId", context.path("refundId").textValue(),
                                "amountCents", context.path("amountCents").textValue(), "currency", "CNY"));
            }
            case SHIP -> {
                require(orderState.equals("PAID"));
                String event = context.path("eventId").textValue();
                String tracking = "CF_SIM_" + order;
                require(jdbc.update("""
                        UPDATE order_fulfillment SET state='SHIPPED',tracking_id=? WHERE order_id=? AND state='PICKED'
                        """, tracking, order) == 1);
                jdbc.update("INSERT INTO fulfillment_event(event_id,order_id,kind,actor_id) VALUES (?,?,'SHIPPED',?)",
                        event, order, context.path("actor").asLong());
                OutboxEvents.append(jdbc, json, order, event, "ORDER_SHIPPED", Map.of("trackingId", tracking));
            }
            case RETURN -> {
                require(orderState.equals("PAID"));
                String event = context.path("eventId").textValue();
                jdbc.update("INSERT INTO return_receipt(order_id,event_id,actor_id) VALUES (?,?,?)",
                        order, event, context.path("actor").asLong());
                require(jdbc.update("""
                        UPDATE trade_refund SET return_state='RECEIVED'
                        WHERE order_id=? AND state='SUCCEEDED' AND return_state='PENDING'
                        """, order) == 1);
                OutboxEvents.append(jdbc, json, order, event, "ORDER_RETURNED", Map.of());
            }
            default -> throw new IllegalStateException("Unknown inventory effect");
        }
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalStateException("Trade state does not match acknowledged inventory action");
        }
    }

    private static String eventId() {
        return UUID.randomUUID().toString();
    }

    private Result validateResult(Command command, JsonNode outcome) {
        String expected = switch (command.purpose().kind) {
            case "RESERVE" -> "INVENTORY_RESERVED";
            case "RELEASE" -> "INVENTORY_RELEASED";
            case "SHIP" -> "INVENTORY_SHIPPED";
            case "RETURN" -> "INVENTORY_RETURNED";
            default -> throw new IllegalStateException("Unknown inventory command kind");
        };
        var type = outcome.path("eventType").textValue();
        boolean accepted = expected.equals(type);
        var code = outcome.path("rejectionCode").textValue();
        var event = outcome.path("eventId").textValue();
        if (!outcome.path("schemaVersion").isInt() || outcome.path("schemaVersion").intValue() != 1
                || !command.id().equals(outcome.path("commandId").textValue())
                || !Long.toString(command.order()).equals(outcome.path("orderId").textValue())
                || !Long.toString(command.version()).equals(outcome.path("operationVersion").textValue())
                || event == null || !event.equals(UUID.fromString(event).toString())
                || (accepted && !outcome.path("rejectionCode").isNull() && !outcome.path("rejectionCode").isMissingNode())
                || (!accepted && (!"INVENTORY_REJECTED".equals(type) || code == null || !code.matches("[A-Z][A-Z0-9_]{0,63}")))) {
            throw new IllegalArgumentException("Inventory outcome does not match command");
        }
        return new Result(accepted, event, code);
    }

    private void releaseCoupon(long order, long buyer) {
        var coupon = jdbc.queryForMap("SELECT coupon_claim_id FROM price_snapshot WHERE order_id=? FOR UPDATE", order)
                .get("coupon_claim_id");
        if (coupon != null && jdbc.update("""
                UPDATE coupon_claim SET state='AVAILABLE',reserved_order=NULL
                WHERE id=? AND buyer_id=? AND state='RESERVED' AND reserved_order=?
                """, coupon, buyer, order) != 1) {
            throw new IllegalStateException("Inventory compensation cannot release the reserved coupon");
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode inventory outbox payload", failure);
        }
    }

    private JsonNode decode(String value) {
        try {
            return json.readTree(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot decode inventory outbox context", failure);
        }
    }

    private record Result(boolean accepted, String eventId, String code) {}
}
