package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.identity.ApiErrors.ErrorBody;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("database & flash-sale-admission & flash-sale-orders & flash-sale-recovery")
@RequestMapping("/api/admin/flash-sales/{id}/admission-rebuild")
@PreAuthorize("hasRole('ADMIN')")
public class FlashSaleRebuildController {
    private final FlashSaleRebuildStore store;
    private final FlashSaleService sales;
    private final FlashSaleRedis redis;
    public FlashSaleRebuildController(FlashSaleRebuildStore store,FlashSaleService sales,FlashSaleRedis redis) {
        this.store=store;this.sales=sales;this.redis=redis;
    }
    @PostMapping("/pause")
    public Map<String,String> pause(@PathVariable long id) { store.pause(id);return Map.of("admission","PAUSED"); }
    @PostMapping
    public Map<String,Object> rebuild(@PathVariable long id) {
        var plan=store.prepare(id,FlashSaleService.actor());
        var activity=sales.activity(id);
        var result=redis.rebuild(plan.first()?"INSTALL":"CHECK",activity,plan);
        if(!"READY".equals(result.decision())) throw new FlashSaleRedis.Unavailable();
        store.installed(plan);
        result=redis.rebuild("OPEN",activity,plan);
        if(!"READY".equals(result.decision())) throw new FlashSaleRedis.Unavailable();
        store.resume(plan);
        return Map.of("epoch",plan.epoch(),"admission","OPEN","remaining",result.remaining());
    }
    @ExceptionHandler(FlashSaleRedis.Unavailable.class)
    ResponseEntity<ErrorBody> unavailable() {
        return ResponseEntity.status(503).body(new ErrorBody("FLASH_SALE_REBUILD_PENDING",
                "Admission remains paused; retry the original rebuild, never initialize a missing ledger"));
    }
}
