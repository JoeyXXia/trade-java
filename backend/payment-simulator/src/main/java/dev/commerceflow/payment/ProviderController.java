package dev.commerceflow.payment;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static dev.commerceflow.payment.ProviderIntents.*;
@RestController @Profile("provider") @RequestMapping("/api/provider/intents")
public class ProviderController {
 private final ProviderIntents service;public ProviderController(ProviderIntents service){this.service=service;}
 @PutMapping("/{id}") public ResponseEntity<View> create(@PathVariable String id,@RequestBody Create input){var result=service.create(id,input);return ResponseEntity.status(result.fresh()?201:200).body(result.intent());}
 @GetMapping("/{id}") public View get(@PathVariable String id){return service.get(id);}
 @PostMapping("/{id}/close") public View close(@PathVariable String id){return service.close(id);}
 @PostMapping("/{id}/pay") public View pay(@PathVariable String id){return service.pay(id);}
}
