package dev.commerceflow.trade.pricing;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import static dev.commerceflow.trade.pricing.PricingTypes.*;
@RestController @Profile("database")
public class PricingController {
 private final PricingService service;
 public PricingController(PricingService service){this.service=service;}
 @PostMapping("/api/admin/coupons") @ResponseStatus(HttpStatus.CREATED) public java.util.Map<String,String> create(@Valid @RequestBody Campaign input){return java.util.Map.of("id",service.create(input));}
 @PostMapping("/api/coupons/{id}/claim") public Claim claim(@PathVariable long id){return service.claim(id);}
 @PostMapping("/api/pricing/preview") public Price preview(@Valid @RequestBody Request input){return service.preview(input);}
}
