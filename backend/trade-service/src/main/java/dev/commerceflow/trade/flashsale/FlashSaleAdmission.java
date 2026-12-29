package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.catalog.CatalogTypes.Conflict;
import dev.commerceflow.trade.identity.ApiErrors.ErrorBody;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("database & flash-sale-admission")
public class FlashSaleAdmission {
    private final FlashSaleService sales;
    private final AdmissionInitialization initialization;
    private final FlashSaleRedis redis;

    public FlashSaleAdmission(FlashSaleService sales, AdmissionInitialization initialization, FlashSaleRedis redis) {
        this.sales = sales;
        this.initialization = initialization;
        this.redis = redis;
    }

    public record View(String attemptId, String activityId, String epoch, String decision,
                       Integer remainingAtDecision) {}

    @PostMapping("/api/admin/flash-sales/{id}/admission-initialization")
    @PreAuthorize("hasRole('ADMIN')")
    public View initialize(@PathVariable long id) {
        sales.requireAdmissionOpen(id);
        var activity = sales.activity(id);
        boolean first = initialization.claim(activity.id(), activity.epoch());
        return view(null, activity, redis.execute(first ? "INIT" : "STATUS", activity, "", ""));
    }

    @PostMapping("/api/flash-sale-attempts/{id}/admission")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasRole('BUYER')")
    public View admit(@PathVariable UUID id) { return decision(id, "ADMIT"); }

    @GetMapping("/api/flash-sale-attempts/{id}/admission")
    @PreAuthorize("hasRole('BUYER')")
    public View lookup(@PathVariable UUID id) { return decision(id, "LOOKUP"); }

    private View decision(UUID id, String operation) {
        // The owner-checked durable intent is read in a completed SQL transaction first.
        var attempt = sales.attempt(id);
        var activity = sales.activity(Long.parseLong(attempt.activityId()));
        if (!attempt.epoch().equals(activity.epoch())) throw new Conflict("FLASH_SALE_EPOCH_CHANGED");
        if ("ADMIT".equals(operation)) sales.requireAdmissionOpen(Long.parseLong(activity.id()));
        return view(attempt.id(), activity, redis.execute(operation, activity, attempt.id(),
                Long.toString(FlashSaleService.actor())));
    }

    private View view(String attempt, FlashSaleTypes.Activity activity, FlashSaleRedis.Result result) {
        if ("EPOCH_CHANGED".equals(result.decision())) throw new Conflict("FLASH_SALE_EPOCH_CHANGED");
        if ("IDENTITY_CONFLICT".equals(result.decision())) throw new Conflict("FLASH_SALE_IDENTITY_CONFLICT");
        if ("UNAVAILABLE".equals(result.decision())) throw new FlashSaleRedis.Unavailable();
        return new View(attempt, activity.id(), activity.epoch(), result.decision(),
                result.remaining() < 0 ? null : result.remaining());
    }

    @ExceptionHandler(FlashSaleRedis.Unavailable.class)
    ResponseEntity<ErrorBody> unavailable() {
        return ResponseEntity.status(503).body(new ErrorBody("FLASH_SALE_ADMISSION_UNKNOWN",
                "Admission unavailable or outcome unknown; query the original attempt"));
    }
}
