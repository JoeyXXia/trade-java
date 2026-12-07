package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
@RestController @Profile("database & payments")
public class RefundController {
 private final RefundActions actions;private final RefundStore store;
 public RefundController(RefundActions actions,RefundStore store){this.actions=actions;this.store=store;}
 @PostMapping("/api/orders/{id}/refund") @PreAuthorize("hasRole('BUYER')")
 public RefundStore.View request(@PathVariable long id,@AuthenticationPrincipal Jwt jwt){return actions.request(id,Long.parseLong(jwt.getSubject()));}
 @GetMapping("/api/orders/{id}/refund") @PreAuthorize("hasRole('BUYER')")
 public RefundStore.View get(@PathVariable long id,@AuthenticationPrincipal Jwt jwt){return store.status(id,Long.parseLong(jwt.getSubject()));}
 @PostMapping("/api/payments/provider-refund-callback")
 public RefundStore.View callback(jakarta.servlet.http.HttpServletRequest request,@RequestHeader(value="X-Provider-Event-Signature",required=false) String signature)throws java.io.IOException{return actions.apply(request.getInputStream().readNBytes(16385),signature);}
}
