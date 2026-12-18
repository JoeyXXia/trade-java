package dev.commerceflow.contracts.inventory.v1;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Wire DTOs for inventory reservations and their asynchronous outcomes. */
public final class InventoryV1 {
    public static final int VERSION = 1;

    private InventoryV1() {}

    public record Line(String skuId, int quantity) {
        public Line {
            positiveDecimal(skuId, "skuId");
            if (quantity < 1 || quantity > 999) {
                throw new IllegalArgumentException("quantity must be between 1 and 999");
            }
        }
    }

    public record Reserve(int schemaVersion, UUID commandId, String orderId, String buyerId,
                          String operationVersion, List<Line> lines) {
        public Reserve {
            commandFields(schemaVersion, commandId, orderId, buyerId, operationVersion);
            if (lines == null || lines.isEmpty() || lines.size() > 50) {
                throw new IllegalArgumentException("lines must contain between 1 and 50 items");
            }
            var skuIds = new HashSet<String>();
            for (Line line : lines) {
                if (line == null || !skuIds.add(line.skuId())) {
                    throw new IllegalArgumentException("lines must contain distinct SKU IDs");
                }
            }
            lines = List.copyOf(lines);
        }
    }

    public record Release(int schemaVersion, UUID commandId, String orderId, String buyerId,
                          String operationVersion, String reason) {
        public Release {
            commandFields(schemaVersion, commandId, orderId, buyerId, operationVersion);
            if (reason == null || reason.isBlank() || reason.length() > 255) {
                throw new IllegalArgumentException("reason must contain 1 to 255 characters");
            }
        }
    }

    public record Movement(int schemaVersion, UUID commandId, String orderId, String buyerId,
                           String operationVersion, String actorId) {
        public Movement {
            commandFields(schemaVersion, commandId, orderId, buyerId, operationVersion);
            positiveDecimal(actorId, "actorId");
        }
    }

    public enum EventType {
        INVENTORY_RESERVED,
        INVENTORY_RELEASED,
        INVENTORY_SHIPPED,
        INVENTORY_RETURNED,
        INVENTORY_REJECTED
    }

    public record Outcome(int schemaVersion, UUID eventId, EventType eventType, UUID commandId,
                          String orderId, String operationVersion, Instant occurredAt,
                          UUID traceId, String rejectionCode) {
        public Outcome {
            version(schemaVersion);
            Objects.requireNonNull(eventId, "eventId");
            Objects.requireNonNull(eventType, "eventType");
            Objects.requireNonNull(commandId, "commandId");
            Objects.requireNonNull(occurredAt, "occurredAt");
            Objects.requireNonNull(traceId, "traceId");
            positiveDecimal(orderId, "orderId");
            positiveDecimal(operationVersion, "operationVersion");
            if (eventType == EventType.INVENTORY_REJECTED) {
                if (rejectionCode == null || !rejectionCode.matches("[A-Z][A-Z0-9_]{0,63}")) {
                    throw new IllegalArgumentException("a stable rejectionCode is required");
                }
            } else if (rejectionCode != null) {
                throw new IllegalArgumentException("rejectionCode is only valid for rejected outcomes");
            }
        }
    }

    private static void commandFields(int schemaVersion, UUID commandId, String orderId,
                                      String buyerId, String operationVersion) {
        version(schemaVersion);
        Objects.requireNonNull(commandId, "commandId");
        positiveDecimal(orderId, "orderId");
        positiveDecimal(buyerId, "buyerId");
        positiveDecimal(operationVersion, "operationVersion");
    }

    private static void version(int schemaVersion) {
        if (schemaVersion != VERSION) {
            throw new IllegalArgumentException("unsupported inventory schemaVersion");
        }
    }

    private static void positiveDecimal(String value, String field) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException(field + " must be a canonical positive decimal string");
        }
        try {
            Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException(field + " exceeds the signed 64-bit range", overflow);
        }
    }
}
