package dev.commerceflow.trade.flashsale;

import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import static dev.commerceflow.trade.flashsale.FlashSaleTypes.*;

@RestController
@Profile("database")
public class FlashSaleController {
    private final FlashSaleService service;

    public FlashSaleController(FlashSaleService service) {
        this.service = service;
    }

    @PostMapping("/api/admin/flash-sales")
    @ResponseStatus(HttpStatus.CREATED)
    public Activity create(@Valid @RequestBody Create input) {
        return service.create(input);
    }

    @GetMapping("/api/flash-sales/{id}")
    public Activity activity(@PathVariable long id) {
        return service.activity(id);
    }

    @PostMapping("/api/flash-sales/{id}/attempts")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Attempt submit(@PathVariable long id) {
        return service.submit(id);
    }

    @GetMapping("/api/flash-sale-attempts/{id}")
    public Attempt attempt(@PathVariable UUID id) {
        return service.attempt(id);
    }
}
