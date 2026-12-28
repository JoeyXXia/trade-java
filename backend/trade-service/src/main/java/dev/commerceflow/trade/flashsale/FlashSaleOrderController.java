package dev.commerceflow.trade.flashsale;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import dev.commerceflow.trade.catalog.CatalogTypes.*;
import dev.commerceflow.trade.identity.ApiErrors.ErrorBody;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("database & flash-sale-orders")
@PreAuthorize("hasRole('BUYER')")
public class FlashSaleOrderController {
    private final FlashSaleService sales;
    private final FlashSaleRedis redis;
    private final FlashSaleOrders orders;
    public FlashSaleOrderController(FlashSaleService sales,FlashSaleRedis redis,FlashSaleOrders orders) {
        this.sales=sales; this.redis=redis; this.orders=orders;
    }
    public record Shipping(@JsonDeserialize(using=StringOnly.class) String receiver,
                           @JsonDeserialize(using=StringOnly.class) String address) {}

    @PostMapping("/api/flash-sale-attempts/{id}/orders")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public FlashSaleOrders.Result submit(@PathVariable UUID id,@RequestBody Shipping body) {
        var shipping=FlashSaleOrders.canonical(new FlashSaleOrders.Shipping(body.receiver(),body.address()));
        var existing=orders.get(id);
        if(!"PENDING_ADMISSION".equals(existing.state()) && !"PREPARED".equals(existing.state())) {
            var original=sales.attempt(id);
            return orders.queue(id,original.epoch(),shipping);
        }
        var attempt=sales.attempt(id); var activity=sales.activity(Long.parseLong(attempt.activityId()));
        if(!attempt.epoch().equals(activity.epoch())) throw new Conflict("FLASH_SALE_EPOCH_CHANGED");
        var decision=redis.execute("LOOKUP",activity,attempt.id(),Long.toString(FlashSaleService.actor()));
        if("UNAVAILABLE".equals(decision.decision())) throw new FlashSaleRedis.Unavailable();
        if(!"ADMITTED".equals(decision.decision())) throw new Conflict("FLASH_SALE_NOT_ADMITTED");
        return orders.queue(id,attempt.epoch(),shipping);
    }

    @GetMapping("/api/flash-sale-attempts/{id}/result")
    public FlashSaleOrders.Result get(@PathVariable UUID id) { return orders.get(id); }

    @ExceptionHandler(FlashSaleRedis.Unavailable.class)
    ResponseEntity<ErrorBody> unavailable() {
        return ResponseEntity.status(503).body(new ErrorBody("FLASH_SALE_ADMISSION_UNKNOWN","Query the original attempt before retrying"));
    }
}
