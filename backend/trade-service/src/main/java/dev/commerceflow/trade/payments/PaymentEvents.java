package dev.commerceflow.trade.payments;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database & payments")
public class PaymentEvents {
 private final PaymentProtocol protocol;private final ObjectMapper json;private final PaymentSettlement settlement;
 public PaymentEvents(PaymentProtocol protocol,ObjectMapper json,PaymentSettlement settlement){this.protocol=protocol;this.json=json;this.settlement=settlement;}
 public Accepted apply(byte[] raw,String signature){
  if(raw.length>16384)throw new Invalid();if(!protocol.valid(raw,signature))throw new Unauthorized();Event e;
  try{e=json.readValue(raw,Event.class);if(e==null||e.schemaVersion()==null||e.schemaVersion()!=1||!"PAYMENT_SUCCEEDED".equals(e.eventType())||e.intentId()==null||!e.intentId().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))throw new Invalid();
   dev.commerceflow.trade.catalog.CatalogTypes.number(e.orderId(),true);dev.commerceflow.trade.catalog.CatalogTypes.number(e.amountCents(),true);
   String uuid="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";if(e.eventId()==null||e.paymentId()==null||!e.eventId().matches(uuid)||!e.paymentId().matches(uuid)||e.paidAt()==null)throw new Invalid();
   var paid=java.time.Instant.parse(e.paidAt());if(paid.isAfter(java.time.Instant.now().plusSeconds(60))||paid.isBefore(java.time.Instant.EPOCH.plusSeconds(1))||paid.isAfter(java.time.Instant.parse("2038-01-01T00:00:00Z")))throw new Invalid();
  }catch(java.io.IOException|IllegalArgumentException|java.time.format.DateTimeParseException ex){throw new Invalid();}
  return settlement.accept(e,protocol.hash(raw));
 }
}
