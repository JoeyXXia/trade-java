package dev.commerceflow.payment;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
@RestController @Profile("provider") @RequestMapping("/api/provider/refunds")
public class ProviderRefundController {
 private final ProviderRefunds refunds;public ProviderRefundController(ProviderRefunds refunds){this.refunds=refunds;}
 @PutMapping("/{id}") public ProviderRefunds.View create(@PathVariable String id,@RequestBody ProviderRefunds.Input input){return refunds.create(id,input);}
 @GetMapping("/{id}") public ProviderRefunds.View get(@PathVariable String id){return refunds.get(id);}
}
