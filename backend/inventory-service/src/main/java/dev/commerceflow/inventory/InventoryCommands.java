package dev.commerceflow.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.contracts.inventory.v1.InventoryV1;
import dev.commerceflow.contracts.inventory.v1.InventoryV1.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class InventoryCommands {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    InventoryCommands(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public Outcome reserve(Reserve request, UUID trace) {
        var lines = request.lines().stream()
                .sorted(Comparator.comparingLong(line -> Long.parseLong(line.skuId()))).toList();
        var canonical = new Reserve(request.schemaVersion(), request.commandId(), request.orderId(),
                request.buyerId(), request.operationVersion(), lines);
        return execute(request.commandId(), request.orderId(), request.operationVersion(), "reserve", canonical,
                trace, () -> reserveStock(canonical, trace));
    }

    @Transactional
    public Outcome release(Release request, UUID trace) {
        return execute(request.commandId(), request.orderId(), request.operationVersion(), "release", request,
                trace, () -> releaseStock(request, trace));
    }

    @Transactional
    public Outcome ship(Movement request, UUID trace) {
        return execute(request.commandId(), request.orderId(), request.operationVersion(), "ship", request,
                trace, () -> moveStock(request, MovementKind.SHIP, trace));
    }

    @Transactional
    public Outcome returned(Movement request, UUID trace) {
        return execute(request.commandId(), request.orderId(), request.operationVersion(), "return", request,
                trace, () -> moveStock(request, MovementKind.RETURN, trace));
    }

    Outcome result(long orderId, UUID commandId) {
        return jdbc.query("SELECT outcome FROM inventory_command WHERE order_id=? AND command_id=?",
                (row, ignored) -> read(row.getString(1)), orderId, commandId.toString()).stream()
                .findFirst().orElseThrow(UnknownCommand::new);
    }

    private Outcome execute(UUID commandId, String orderId, String operationVersion, String kind,
                            Object request, UUID trace, Supplier<Decision> operation) {
        String key = commandId.toString();
        String hash = digest(kind + ":" + write(request));
        jdbc.update("""
                INSERT INTO inventory_command(command_id,order_id,request_hash) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE command_id=command_id
                """, key, Long.parseLong(orderId), hash);
        var prior = jdbc.queryForMap("SELECT request_hash,outcome FROM inventory_command WHERE command_id=? FOR UPDATE", key);
        if (!hash.equals(prior.get("request_hash"))) {
            throw new CommandConflict();
        }
        var saved = (String) prior.get("outcome");
        if (saved != null) {
            return read(saved);
        }

        var decision = operation.get();
        var outcome = new Outcome(InventoryV1.VERSION, UUID.randomUUID(), decision.type(), commandId,
                orderId, operationVersion, Instant.now().truncatedTo(ChronoUnit.MICROS), trace, decision.rejection());
        jdbc.update("UPDATE inventory_command SET outcome=? WHERE command_id=?", write(outcome), key);
        return outcome;
    }

    private Decision reserveStock(Reserve request, UUID trace) {
        long order = Long.parseLong(request.orderId());
        long buyer = Long.parseLong(request.buyerId());
        var fingerprint = new StringBuilder(request.buyerId());
        request.lines().forEach(line -> fingerprint.append('|').append(line.skuId()).append(':').append(line.quantity()));
        String holdHash = digest(fingerprint.toString());
        var hold = ensureAndLockHold(order, buyer);
        if (hold.buyer() != buyer) {
            return Decision.reject("INVENTORY_REQUEST_CONFLICT");
        }
        if (!advanceVersion(order, hold, request.operationVersion())) {
            return Decision.reject("INVENTORY_STALE_OPERATION");
        }
        if (hold.state().equals("RESERVED") && holdHash.equals(hold.requestHash())) {
            return Decision.reserved();
        }
        if (!hold.state().equals("OPEN")) {
            return Decision.reject("INVENTORY_STATE_CONFLICT");
        }

        var stocks = lockStock(request.lines());
        for (var line : stocks) {
            var stock = line.stock();
            if (stock == null) {
                return Decision.reject("INVENTORY_SKU_UNAVAILABLE");
            }
            if (stock.version() == Long.MAX_VALUE) {
                return Decision.reject("INVENTORY_VERSION_EXHAUSTED");
            }
            if (stock.physical() - stock.reserved() < line.quantity()) {
                return Decision.reject("INSUFFICIENT_STOCK");
            }
        }

        for (var line : stocks) {
            change(order, line, 0, line.quantity(), "RESERVE", "Order reservation", buyer, trace);
            jdbc.update("INSERT INTO inventory_reservation_line(order_id,sku_id,quantity) VALUES (?,?,?)",
                    order, line.sku(), line.quantity());
        }
        jdbc.update("UPDATE inventory_reservation SET state='RESERVED',request_hash=? WHERE order_id=?", holdHash, order);
        return Decision.reserved();
    }

    private Decision releaseStock(Release request, UUID trace) {
        long order = Long.parseLong(request.orderId());
        long buyer = Long.parseLong(request.buyerId());
        var hold = ensureAndLockHold(order, buyer);
        if (hold.buyer() != buyer) {
            return Decision.reject("INVENTORY_RESERVATION_UNAVAILABLE");
        }
        if (!advanceVersion(order, hold, request.operationVersion())) {
            return Decision.reject("INVENTORY_STALE_OPERATION");
        }
        var state = hold.state();
        if (state.equals("RELEASED")) {
            return Decision.released();
        }
        if (state.equals("OPEN")) {
            jdbc.update("UPDATE inventory_reservation SET state='RELEASED' WHERE order_id=?", order);
            return Decision.released();
        }
        if (!state.equals("RESERVED")) {
            return Decision.reject("INVENTORY_STATE_CONFLICT");
        }

        var stocks = lockStock(heldLines(order, "RESERVED"));
        if (stocks.isEmpty() || stocks.stream().anyMatch(line ->
                line.stock() == null || line.stock().reserved() < line.quantity())) {
            throw new IllegalStateException("Inconsistent held stock");
        }
        if (stocks.stream().anyMatch(line -> line.stock().version() == Long.MAX_VALUE)) {
            return Decision.reject("INVENTORY_VERSION_EXHAUSTED");
        }
        for (var line : stocks) {
            change(order, line, 0, -line.quantity(), "RELEASE", request.reason(), buyer, trace);
        }
        setHoldState(order, "RELEASED");
        return Decision.released();
    }

    private List<Line> heldLines(long order, String state) {
        return jdbc.query("""
                SELECT sku_id,quantity,state FROM inventory_reservation_line WHERE order_id=? ORDER BY sku_id FOR UPDATE
                """, (row, ignored) -> {
                    if (!state.equals(row.getString(3))) {
                        throw new IllegalStateException("Inconsistent held line");
                    }
                    return new Line(row.getString(1), row.getInt(2));
                }, order);
    }

    private Decision moveStock(Movement request, MovementKind kind, UUID trace) {
        long order = Long.parseLong(request.orderId());
        long buyer = Long.parseLong(request.buyerId());
        var rows = lockHold(order);
        if (rows.isEmpty() || rows.getFirst().buyer() != buyer) {
            return Decision.reject("INVENTORY_RESERVATION_UNAVAILABLE");
        }
        var hold = rows.getFirst();
        if (!advanceVersion(order, hold, request.operationVersion())) {
            return Decision.reject("INVENTORY_STALE_OPERATION");
        }
        if (kind.after.equals(hold.state())) {
            return new Decision(kind.event, null);
        }
        if (!kind.before.equals(hold.state())) {
            return Decision.reject("INVENTORY_STATE_CONFLICT");
        }

        var stocks = lockStock(heldLines(order, kind.before));
        if (stocks.isEmpty() || stocks.stream().anyMatch(line -> line.stock() == null)) {
            throw new IllegalStateException("Missing held stock");
        }
        for (var line : stocks) {
            var stock = line.stock();
            if (stock.version() == Long.MAX_VALUE) {
                return Decision.reject("INVENTORY_VERSION_EXHAUSTED");
            }
            if (kind == MovementKind.SHIP && stock.reserved() < line.quantity()) {
                throw new IllegalStateException("Inconsistent shipped stock");
            }
            if (kind == MovementKind.RETURN && stock.physical() > Long.MAX_VALUE - line.quantity()) {
                return Decision.reject("INVENTORY_PHYSICAL_OVERFLOW");
            }
        }
        long actor = Long.parseLong(request.actorId());
        for (var line : stocks) {
            int physicalDelta = kind == MovementKind.SHIP ? -line.quantity() : line.quantity();
            int reservedDelta = kind == MovementKind.SHIP ? physicalDelta : 0;
            change(order, line, physicalDelta, reservedDelta, kind.name(), kind.reason, actor, trace);
        }
        setHoldState(order, kind.after);
        return new Decision(kind.event, null);
    }

    private void setHoldState(long order, String state) {
        jdbc.update("UPDATE inventory_reservation_line SET state=? WHERE order_id=?", state, order);
        jdbc.update("UPDATE inventory_reservation SET state=? WHERE order_id=?", state, order);
    }

    private Hold ensureAndLockHold(long order, long buyer) {
        jdbc.update("""
                INSERT INTO inventory_reservation(order_id,buyer_id,creation_token) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE order_id=order_id
                """, order, buyer, UUID.randomUUID().toString());
        return lockHold(order).getFirst();
    }

    private List<Hold> lockHold(long order) {
        return jdbc.query("""
                SELECT buyer_id,state,request_hash,operation_version FROM inventory_reservation WHERE order_id=? FOR UPDATE
                """, (row, ignored) -> new Hold(row.getLong(1), row.getString(2), row.getString(3), row.getLong(4)), order);
    }

    private boolean advanceVersion(long order, Hold hold, String operationVersion) {
        long version = Long.parseLong(operationVersion);
        if (version <= hold.operationVersion()) {
            return false;
        }
        jdbc.update("UPDATE inventory_reservation SET operation_version=? WHERE order_id=?", version, order);
        return true;
    }

    private List<StockLine> lockStock(List<Line> lines) {
        return lines.stream().map(line -> {
            long sku = Long.parseLong(line.skuId());
            var stocks = jdbc.query("SELECT physical,reserved,version FROM inventory_stock WHERE sku_id=? FOR UPDATE",
                    (row, ignored) -> new Stock(row.getLong(1), row.getLong(2), row.getLong(3)), sku);
            return new StockLine(sku, line.quantity(), stocks.isEmpty() ? null : stocks.getFirst());
        }).toList();
    }

    private void change(long order, StockLine line, int physicalDelta, int reservedDelta,
                        String kind, String reason, long actor, UUID trace) {
        var before = line.stock();
        long physical = before.physical() + physicalDelta;
        long reserved = before.reserved() + reservedDelta;
        long version = before.version() + 1;
        jdbc.update("UPDATE inventory_stock SET physical=?,reserved=?,version=? WHERE sku_id=?", physical, reserved, version, line.sku());
        jdbc.update("""
                INSERT INTO inventory_event(id,sku_id,order_id,kind,stock_version,before_physical,before_reserved,
                  after_physical,after_reserved,reason,actor_user_id,trace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), line.sku(), order, kind, version, before.physical(),
                before.reserved(), physical, reserved, reason, actor, trace.toString());
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode inventory command", failure);
        }
    }

    private Outcome read(String value) {
        try {
            return json.readValue(value, Outcome.class);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot read saved inventory outcome", failure);
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private record Stock(long physical, long reserved, long version) {}
    private record Hold(long buyer, String state, String requestHash, long operationVersion) {}
    private record StockLine(long sku, int quantity, Stock stock) {}
    private enum MovementKind {
        SHIP("RESERVED", "SHIPPED", EventType.INVENTORY_SHIPPED, "Simulated shipment"),
        RETURN("SHIPPED", "RETURNED", EventType.INVENTORY_RETURNED, "Return physically inspected");

        final String before;
        final String after;
        final EventType event;
        final String reason;

        MovementKind(String before, String after, EventType event, String reason) {
            this.before = before;
            this.after = after;
            this.event = event;
            this.reason = reason;
        }
    }
    private record Decision(EventType type, String rejection) {
        static Decision reserved() { return new Decision(EventType.INVENTORY_RESERVED, null); }
        static Decision released() { return new Decision(EventType.INVENTORY_RELEASED, null); }
        static Decision reject(String code) { return new Decision(EventType.INVENTORY_REJECTED, code); }
    }

    static final class CommandConflict extends RuntimeException {}
    static final class UnknownCommand extends RuntimeException {}
}
