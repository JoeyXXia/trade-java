package dev.commerceflow.trade.inventory;

import java.util.List;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import static dev.commerceflow.trade.inventory.InventoryTypes.*;

@RestController @Profile("database") @RequestMapping("/api/admin/inventory/skus")
public class InventoryController {
    private final InventoryManagement service;
    public InventoryController(InventoryManagement service){this.service=service;}
    @GetMapping("/{id}") public StockView get(@PathVariable long id){return service.get(id);}
    @GetMapping("/{id}/events") public List<Event> events(@PathVariable long id,@RequestParam(defaultValue="20") int limit){return service.history(id,limit);}
    @PostMapping("/{id}") @ResponseStatus(HttpStatus.CREATED)
    public StockView initialize(@PathVariable long id,@Valid @RequestBody Initialize body){return service.initialize(id,body);}
    @PutMapping("/{id}") public StockView adjust(@PathVariable long id,@Valid @RequestBody Adjust body){return service.adjust(id,body);}
}
