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
import java.util.function.Function;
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
    public Outcome reserve(Reserve request) {
        var lines = request.lines().stream()
                .sorted(Comparator.comparingLong(line -> Long.parseLong(line.skuId()))).toList();
        var canonical = new Reserve(request.schemaVersion(), request.commandId(), request.orderId(),
                request.buyerId(), request.operationVersion(), lines);
        return execute(request.commandId(), request.orderId(), request.operationVersion(), "reserve", canonical,
                trace -> reserveStock(canonical, trace));
    }

    @Transactional
    public Outcome release(Release request) {
        return execute(request.commandId(), request.orderId(), request.operationVersion(), "release", request,
                trace -> releaseStock(request, trace));
    }

    Outcome result(long orderId, UUID commandId) {
        return jdbc.query("SELECT outcome FROM inventory_command WHERE order_id=? AND command_id=?",
                (row, ignored) -> read(row.getString(1)), orderId, commandId.toString()).stream()
                .findFirst().orElseThrow(UnknownCommand::new);
    }

    private Outcome execute(UUID commandId, String orderId, String operationVersion, String kind,
                            Object request, Function<UUID, Decision> operation) {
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

        var trace = UUID.randomUUID();
        var decision = operation.apply(trace);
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
        jdbc.update("""
                INSERT INTO inventory_reservation(order_id,buyer_id,creation_token) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE order_id=order_id
                """, order, buyer, UUID.randomUUID().toString());
        var hold = lockHold(order).getFirst();
        if (hold.buyer() != buyer) {
            return Decision.reject("INVENTORY_REQUEST_CONFLICT");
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
            change(order, line, line.quantity(), "RESERVE", "Order reservation", buyer, trace);
            jdbc.update("INSERT INTO inventory_reservation_line(order_id,sku_id,quantity) VALUES (?,?,?)",
                    order, line.sku(), line.quantity());
        }
        jdbc.update("UPDATE inventory_reservation SET state='RESERVED',request_hash=? WHERE order_id=?", holdHash, order);
        return Decision.reserved();
    }

    private Decision releaseStock(Release request, UUID trace) {
        long order = Long.parseLong(request.orderId());
        long buyer = Long.parseLong(request.buyerId());
        var holds = lockHold(order);
        if (holds.isEmpty() || holds.getFirst().buyer() != buyer) {
            return Decision.reject("INVENTORY_RESERVATION_UNAVAILABLE");
        }
        var state = holds.getFirst().state();
        if (state.equals("RELEASED")) {
            return Decision.released();
        }
        if (!state.equals("RESERVED")) {
            return Decision.reject("INVENTORY_STATE_CONFLICT");
        }

        var lines = jdbc.query("""
                SELECT sku_id,quantity,state FROM inventory_reservation_line WHERE order_id=? ORDER BY sku_id FOR UPDATE
                """, (row, ignored) -> {
                    if (!"RESERVED".equals(row.getString(3))) {
                        throw new IllegalStateException("Inconsistent held line");
                    }
                    return new Line(row.getString(1), row.getInt(2));
                }, order);
        var stocks = lockStock(lines);
        if (stocks.isEmpty() || stocks.stream().anyMatch(line ->
                line.stock() == null || line.stock().reserved() < line.quantity())) {
            throw new IllegalStateException("Inconsistent held stock");
        }
        if (stocks.stream().anyMatch(line -> line.stock().version() == Long.MAX_VALUE)) {
            return Decision.reject("INVENTORY_VERSION_EXHAUSTED");
        }
        for (var line : stocks) {
            change(order, line, -line.quantity(), "RELEASE", request.reason(), buyer, trace);
        }
        jdbc.update("UPDATE inventory_reservation_line SET state='RELEASED' WHERE order_id=?", order);
        jdbc.update("UPDATE inventory_reservation SET state='RELEASED' WHERE order_id=?", order);
        return Decision.released();
    }

    private List<Hold> lockHold(long order) {
        return jdbc.query("SELECT buyer_id,state,request_hash FROM inventory_reservation WHERE order_id=? FOR UPDATE",
                (row, ignored) -> new Hold(row.getLong(1), row.getString(2), row.getString(3)), order);
    }

    private List<StockLine> lockStock(List<Line> lines) {
        return lines.stream().map(line -> {
            long sku = Long.parseLong(line.skuId());
            var stocks = jdbc.query("SELECT physical,reserved,version FROM inventory_stock WHERE sku_id=? FOR UPDATE",
                    (row, ignored) -> new Stock(row.getLong(1), row.getLong(2), row.getLong(3)), sku);
            return new StockLine(sku, line.quantity(), stocks.isEmpty() ? null : stocks.getFirst());
        }).toList();
    }

    private void change(long order, StockLine line, int delta, String kind, String reason, long actor, UUID trace) {
        var before = line.stock();
        long reserved = before.reserved() + delta;
        long version = before.version() + 1;
        jdbc.update("UPDATE inventory_stock SET reserved=?,version=? WHERE sku_id=?", reserved, version, line.sku());
        jdbc.update("""
                INSERT INTO inventory_event(id,sku_id,order_id,kind,stock_version,before_physical,before_reserved,
                  after_physical,after_reserved,reason,actor_user_id,trace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID().toString(), line.sku(), order, kind, version, before.physical(),
                before.reserved(), before.physical(), reserved, reason, actor, trace.toString());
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
    private record Hold(long buyer, String state, String requestHash) {}
    private record StockLine(long sku, int quantity, Stock stock) {}
    private record Decision(EventType type, String rejection) {
        static Decision reserved() { return new Decision(EventType.INVENTORY_RESERVED, null); }
        static Decision released() { return new Decision(EventType.INVENTORY_RELEASED, null); }
        static Decision reject(String code) { return new Decision(EventType.INVENTORY_REJECTED, code); }
    }

    static final class CommandConflict extends RuntimeException {}
    static final class UnknownCommand extends RuntimeException {}
}
