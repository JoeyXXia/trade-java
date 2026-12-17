package dev.commerceflow.trade.inventory;

import java.util.List;

/** Inventory operations used by the local Trade transaction coordinator. */
public interface OrderInventory {
    record Line(long skuId, int quantity) {}

    void reserve(long orderId, long buyerId, List<Line> lines);

    boolean lockReservedHold(long orderId, long buyerId);

    void release(long orderId, String reason);

    void ship(long orderId, long actorId);

    void returned(long orderId, long actorId);
}
