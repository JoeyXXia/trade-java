package dev.commerceflow.trade.payments;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database & payments")
public class RefundActions {
 private final RefundStore store;private final ProviderClient provider;private final PaymentProtocol protocol;private final ObjectMapper json;
 public RefundActions(RefundStore store,ProviderClient provider,PaymentProtocol protocol,ObjectMapper json){this.store=store;this.provider=provider;this.protocol=protocol;this.json=json;}
 public RefundStore.View request(long order,long buyer){var r=store.prepare(order,buyer);if(r.state().equals("SUCCEEDED"))return r;String path="/api/provider/refunds/"+r.refundId();JsonNode result;
  try{result=provider.request("GET",path,new byte[0]);}catch(RemoteMissing e){byte[] body;try{body=json.writeValueAsBytes(Map.of("intentId","pay_order_"+order,"paymentId",r.paymentId(),"amountCents",r.amountCents(),"currency","CNY"));}catch(java.io.IOException ex){throw new IllegalStateException(ex);}result=provider.request("PUT",path,body);}
  if(!r.refundId().equals(result.path("id").asText())||!"SUCCEEDED".equals(result.path("state").asText())||!result.path("receipt").path("payload").isTextual()||!result.path("receipt").path("signature").isTextual())throw new Unavailable();var receipt=result.path("receipt");apply(receipt.path("payload").textValue().getBytes(java.nio.charset.StandardCharsets.UTF_8),receipt.path("signature").textValue());return store.status(order,buyer);
 }
 public RefundStore.View apply(byte[] raw,String signature){if(raw.length>16384)throw new Invalid();if(!protocol.valid(raw,signature))throw new Unauthorized();JsonNode e;
  try{e=json.readTree(raw);Set<String> names=new HashSet<>();if(e==null||!e.isObject())throw new Invalid();e.fieldNames().forEachRemaining(names::add);if(!names.equals(Set.of("eventId","schemaVersion","eventType","refundId","orderId","paymentId","amountCents","currency","refundedAt")))throw new Invalid();
   for(String f:List.of("eventId","eventType","refundId","orderId","paymentId","amountCents","currency","refundedAt"))if(!e.path(f).isTextual())throw new Invalid();
   if(!e.path("schemaVersion").isInt()||e.path("schemaVersion").intValue()!=1||!e.path("eventType").textValue().equals("REFUND_SUCCEEDED")||!e.path("refundId").textValue().matches("refund_order_[1-9][0-9]{0,18}"))throw new Invalid();
   String uuid="[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";if(!e.path("eventId").textValue().matches(uuid)||!e.path("paymentId").textValue().matches(uuid))throw new Invalid();dev.commerceflow.trade.catalog.CatalogTypes.number(e.path("orderId").textValue(),true);dev.commerceflow.trade.catalog.CatalogTypes.number(e.path("amountCents").textValue(),true);
   var time=java.time.Instant.parse(e.path("refundedAt").textValue());if(time.isBefore(java.time.Instant.EPOCH.plusSeconds(1))||time.isAfter(java.time.Instant.now().plusSeconds(60))||time.isAfter(java.time.Instant.parse("2038-01-01T00:00:00Z")))throw new Invalid();
  }catch(java.io.IOException|java.time.format.DateTimeParseException|IllegalArgumentException ex){throw new Invalid();}return store.accept(e,protocol.hash(raw));
 }
}
