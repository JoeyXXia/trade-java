package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@RestController @Profile("database & payments")
public class PaymentController {
 private final PaymentActions actions;private final PaymentStore store;private final PaymentEvents events;
 public PaymentController(PaymentActions actions,PaymentStore store,PaymentEvents events){this.actions=actions;this.store=store;this.events=events;}
 @GetMapping("/api/orders/{id}/payment") @PreAuthorize("hasRole('BUYER')")
 public Status status(@PathVariable long id,@AuthenticationPrincipal Jwt jwt){return store.status(id,Long.parseLong(jwt.getSubject()));}
 @PostMapping("/api/orders/{id}/payment") @PreAuthorize("hasRole('BUYER')")
 public Status pay(@PathVariable long id,@AuthenticationPrincipal Jwt jwt){return actions.pay(id,Long.parseLong(jwt.getSubject()));}
 @PostMapping("/api/payments/provider-callback")
 public Accepted callback(jakarta.servlet.http.HttpServletRequest request,@RequestHeader(value="X-Provider-Event-Signature",required=false) String signature)throws java.io.IOException{return events.apply(request.getInputStream().readNBytes(16385),signature);}
}
