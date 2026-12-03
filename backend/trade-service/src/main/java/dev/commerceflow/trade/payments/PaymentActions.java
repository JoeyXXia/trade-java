package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database & payments")
public class PaymentActions {
 private final PaymentStore store;private final ProviderClient provider;private final PaymentEvents events;
 public PaymentActions(PaymentStore store,ProviderClient provider,PaymentEvents events){this.store=store;this.provider=provider;this.events=events;}
 // Each local transaction completes before remote I/O. Unknown outcomes retain the same intent and holds.
 public Status pay(long order,long buyer){var p=store.prepare(order,buyer);if(!p.state().equals("PAID")){
  var receipt=provider.pay(p);if(!receipt.path("payload").isTextual()||!receipt.path("signature").isTextual())throw new Unavailable();
  events.apply(receipt.path("payload").textValue().getBytes(java.nio.charset.StandardCharsets.UTF_8),receipt.path("signature").textValue());
 }return store.status(order,buyer);}
}
