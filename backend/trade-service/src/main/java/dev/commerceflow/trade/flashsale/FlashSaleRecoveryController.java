package dev.commerceflow.trade.flashsale;

import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("database & flash-sale-orders & flash-sale-recovery")
@PreAuthorize("hasRole('BUYER')")
public class FlashSaleRecoveryController {
    private final FlashSaleRecoveryStore store;
    private final FlashSaleOrders orders;
    public FlashSaleRecoveryController(FlashSaleRecoveryStore store,FlashSaleOrders orders) { this.store=store; this.orders=orders; }

    @PostMapping("/api/flash-sale-attempts/{id}/checkout")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public FlashSaleOrders.Result checkout(@PathVariable UUID id,@RequestBody FlashSaleOrderController.Shipping shipping) {
        store.prepare(id,new FlashSaleOrders.Shipping(shipping.receiver(),shipping.address())); return orders.get(id);
    }
}
