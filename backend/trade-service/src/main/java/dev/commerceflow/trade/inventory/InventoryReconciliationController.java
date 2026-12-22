package dev.commerceflow.trade.inventory;

import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("database & inventory-saga & payments")
@RequestMapping("/api/admin/orders/{orderId}/reconciliation")
class InventoryReconciliationController {
    private final InventoryReconciliation reconciliation;
    private final InventoryReconciliationStore store;

    InventoryReconciliationController(InventoryReconciliation reconciliation, InventoryReconciliationStore store) {
        this.reconciliation = reconciliation;
        this.store = store;
    }

    @GetMapping
    InventoryReconciliation.Report report(@PathVariable long orderId, @RequestParam(required = false) UUID commandId) {
        return reconciliation.inspect(orderId, commandId);
    }

    @PostMapping("/commands/{commandId}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, String> retry(@PathVariable long orderId, @PathVariable UUID commandId, @AuthenticationPrincipal Jwt jwt) {
        String state = store.expedite(orderId, commandId, Long.parseLong(jwt.getSubject()));
        return Map.of("commandId", commandId.toString(), "state", state);
    }
}
