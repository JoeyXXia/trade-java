package dev.commerceflow.trade.fulfillment;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
@RestController @Profile("database")
public class FulfillmentController {
 private final Fulfillment service;public FulfillmentController(Fulfillment service){this.service=service;}
 @PostMapping("/api/operations/orders/{id}/pick") @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
 public Fulfillment.View pick(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,@RequestBody Fulfillment.Input input){return service.advance(id,Long.parseLong(jwt.getSubject()),"PICKED",input.eventId(),false);}
 @PostMapping("/api/operations/orders/{id}/ship") @PreAuthorize("hasAnyRole('ADMIN','OPERATOR')")
 public Fulfillment.View ship(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,@RequestBody Fulfillment.Input input){return service.advance(id,Long.parseLong(jwt.getSubject()),"SHIPPED",input.eventId(),false);}
 @PostMapping("/api/orders/{id}/received") @PreAuthorize("hasRole('BUYER')")
 public Fulfillment.View received(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,@RequestBody Fulfillment.Input input){return service.advance(id,Long.parseLong(jwt.getSubject()),"DELIVERED",input.eventId(),true);}
 @GetMapping("/api/orders/{id}/fulfillment") @PreAuthorize("hasRole('BUYER')")
 public Fulfillment.View get(@PathVariable long id,@AuthenticationPrincipal Jwt jwt){return service.get(id,Long.parseLong(jwt.getSubject()));}
}
