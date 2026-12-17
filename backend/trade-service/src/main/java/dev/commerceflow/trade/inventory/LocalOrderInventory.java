package dev.commerceflow.trade.inventory;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("database")
class LocalOrderInventory implements OrderInventory {
    private final InventoryReservations reservations;

    LocalOrderInventory(InventoryReservations reservations) {
        this.reservations = reservations;
    }

    @Override
    public void reserve(long orderId, long buyerId, List<Line> lines) {
        reservations.reserve(orderId, buyerId, lines.stream()
                .map(line -> new InventoryTypes.Line(line.skuId(), line.quantity()))
                .toList());
    }

    @Override
    public boolean lockReservedHold(long orderId, long buyerId) {
        return reservations.lockReservedHold(orderId, buyerId);
    }

    @Override
    public void release(long orderId, String reason) {
        reservations.release(orderId, reason);
    }

    @Override
    public void ship(long orderId, long actorId) {
        reservations.ship(orderId, actorId);
    }

    @Override
    public void returned(long orderId, long actorId) {
        reservations.returned(orderId, actorId);
    }
}
