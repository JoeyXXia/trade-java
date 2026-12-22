package dev.commerceflow.trade.inventory;

import dev.commerceflow.trade.catalog.CatalogTypes.Missing;
import dev.commerceflow.trade.identity.TraceIds;
import dev.commerceflow.trade.payments.PaymentTypes.Conflict;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Profile("database & inventory-saga & payments")
class InventoryReconciliationStore {
    private final JdbcTemplate jdbc;

    InventoryReconciliationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Order(String state, boolean reservationExpired, String intentId, String amount, String paymentId) {}
    record Entry(InventoryReservationSaga.Command command, String status, String error, String eventId,
                 boolean leased, boolean due) {}
    record Snapshot(Order order, List<Entry> entries) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot snapshot(long orderId) {
        var order = order(orderId, false);
        return new Snapshot(order, entries(orderId, false));
    }

    @Transactional
    public String expedite(long orderId, UUID commandId, long actor) {
        var order = order(orderId, true);
        var entries = entries(orderId, true);
        var entry = entries.stream().filter(row -> row.command().id().equals(commandId.toString()))
                .findFirst().orElseThrow(Missing::new);
        if (!entry.equals(entries.getLast()) || !canExpedite(order, entry)) {
            throw new Conflict("INVENTORY_RETRY_NOT_ELIGIBLE");
        }
        if (entry.leased()) {
            throw new Conflict("INVENTORY_RETRY_IN_FLIGHT");
        }
        if (entry.due()) {
            return "ALREADY_DUE";
        }
        jdbc.update("""
                UPDATE inventory_saga_outbox
                SET next_attempt_at=CURRENT_TIMESTAMP(6),lease_token=NULL,lease_until=NULL
                WHERE command_id=?
                """, commandId.toString());
        jdbc.update("""
                INSERT INTO inventory_retry_audit(command_id,actor_id,attempts,trace_id) VALUES (?,?,?,?)
                """, commandId.toString(), actor, entry.command().attempt(), TraceIds.current());
        return "SCHEDULED";
    }

    static boolean canExpedite(Order order, Entry entry) {
        if (!"PENDING".equals(entry.status()) || entry.command().attempt() == 0) {
            return false;
        }
        return switch (entry.command().purpose()) {
            case RESERVE -> "RESERVING".equals(order.state()) && !order.reservationExpired();
            case CANCEL -> "RESERVATION_CANCELING".equals(order.state());
            case CLOSE -> "CLOSING".equals(order.state());
            case REFUND, SHIP, RETURN -> "PAID".equals(order.state());
        };
    }

    private Order order(long orderId, boolean lock) {
        // Lock the same Trade order row as the business transitions before inspecting mutable command state.
        if (lock && jdbc.queryForList("SELECT id FROM trade_order WHERE id=? FOR UPDATE", Long.class, orderId).isEmpty()) {
            throw new Missing();
        }
        return jdbc.query("""
                SELECT o.state,o.created_at<=TIMESTAMPADD(MINUTE,-15,CURRENT_TIMESTAMP(6)) expired,
                       a.intent_id,a.amount_cents,p.payment_id
                FROM trade_order o LEFT JOIN trade_payment_attempt a ON a.order_id=o.id
                  LEFT JOIN trade_payment p ON p.order_id=o.id
                WHERE o.id=?
                """, (row, index) -> new Order(row.getString("state"), row.getBoolean("expired"),
                row.getString("intent_id"), row.getString("amount_cents"), row.getString("payment_id")), orderId)
                .stream().findFirst().orElseThrow(Missing::new);
    }

    private List<Entry> entries(long orderId, boolean lock) {
        var rows = jdbc.query("""
                SELECT command_id,order_id,operation_version,purpose,attempts,trace_id,status,last_error,result_event_id,
                       lease_until>CURRENT_TIMESTAMP(6) leased,next_attempt_at<=CURRENT_TIMESTAMP(6) due
                FROM inventory_saga_outbox WHERE order_id=? ORDER BY operation_version
                """ + (lock ? " FOR UPDATE" : ""), InventoryReconciliationStore::entry, orderId);
        if (rows.isEmpty()) {
            throw new Missing();
        }
        return rows;
    }

    private static Entry entry(ResultSet row, int index) throws SQLException {
        var command = new InventoryReservationSaga.Command(row.getString("command_id"), row.getLong("order_id"),
                row.getLong("operation_version"), InventoryReservationSaga.Purpose.valueOf(row.getString("purpose")),
                null, row.getInt("attempts"), null, row.getString("trace_id"));
        return new Entry(command, row.getString("status"), row.getString("last_error"),
                row.getString("result_event_id"), row.getBoolean("leased"), row.getBoolean("due"));
    }
}
