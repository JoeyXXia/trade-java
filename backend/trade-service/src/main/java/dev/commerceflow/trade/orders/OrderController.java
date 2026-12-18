package dev.commerceflow.trade.orders;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static dev.commerceflow.trade.orders.OrderTypes.*;
@RestController @Profile("database") @RequestMapping("/api/orders")
public class OrderController {
 private final OrderService service;public OrderController(OrderService service){this.service=service;}
 @PostMapping public ResponseEntity<View> create(@RequestHeader("Idempotency-Key") String key,@Valid @RequestBody Create input){var result=service.create(key,input);return ResponseEntity.status(result.replayed()?200:201).body(result.order());}
 @GetMapping("/{id}") public View get(@PathVariable long id){return service.get(id);}
 @PostMapping("/{id}/inventory-cancel") public View cancelInventoryPilot(@PathVariable long id){return service.cancelInventoryPilot(id);}
}
