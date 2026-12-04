package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database & payments")
public class OrderClosure {
 private final ClosureStore store;private final PaymentStore payments;private final ProviderClient provider;private final PaymentEvents events;
 public OrderClosure(ClosureStore store,PaymentStore payments,ProviderClient provider,PaymentEvents events){this.store=store;this.payments=payments;this.provider=provider;this.events=events;}
 public Status close(long order,long buyer){var p=store.begin(order,buyer);if(!p.state().equals("CLOSING"))return payments.status(order,buyer);
  String path="/api/provider/intents/"+p.intentId();provider.request("POST",path+"/close",new byte[0]);var result=provider.request("GET",path,new byte[0]);
  if(!result.path("id").asText().equals(p.intentId()))throw new Unavailable();String state=result.path("state").asText();
  if(state.equals("PAID")){var receipt=result.path("receipt");if(!receipt.path("payload").isTextual()||!receipt.path("signature").isTextual())throw new Unavailable();events.apply(receipt.path("payload").textValue().getBytes(java.nio.charset.StandardCharsets.UTF_8),receipt.path("signature").textValue());}
  else if(state.equals("CLOSED"))store.finish(order,buyer);else throw new Unavailable();return payments.status(order,buyer);
 }
}
