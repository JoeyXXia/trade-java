package dev.commerceflow.trade.fulfillment;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.Authentication;
@RestController @Profile("database")
public class ReturnController {
 private final ReturnReceipts service;public ReturnController(ReturnReceipts service){this.service=service;}
 @PostMapping("/api/operations/orders/{id}/return-receipt") @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
 public java.util.Map<String,Object> receive(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,@RequestBody Fulfillment.Input input){return service.receive(id,Long.parseLong(jwt.getSubject()),input.eventId());}
 @GetMapping("/api/orders/{id}/timeline") @PreAuthorize("hasAnyRole('BUYER','ADMIN','OPERATOR')")
 public java.util.Map<String,Object> timeline(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,Authentication auth){boolean operator=auth.getAuthorities().stream().anyMatch(x->java.util.Set.of("ROLE_ADMIN","ROLE_OPERATOR").contains(x.getAuthority()));return service.timeline(id,Long.parseLong(jwt.getSubject()),operator);}
}
