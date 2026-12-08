package dev.commerceflow.trade.payments;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import dev.commerceflow.trade.inventory.InventoryReservations;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database & payments")
public class RefundStore {
 private final JdbcTemplate jdbc;private final ObjectMapper json;private final InventoryReservations inventory;
 public RefundStore(JdbcTemplate jdbc,ObjectMapper json,InventoryReservations inventory){this.jdbc=jdbc;this.json=json;this.inventory=inventory;jdbc.queryForList("SELECT order_id FROM trade_refund LIMIT 0");}
 public record View(String orderId,String refundId,String state,String paymentId,String amountCents){}
 private void lock(long order,long buyer){jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",Long.class,buyer);if(jdbc.queryForList("SELECT id FROM trade_order WHERE id=? AND buyer_id=? FOR UPDATE",Long.class,order,buyer).isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();}
 @Transactional public View prepare(long order,long buyer){lock(order,buyer);if(!"PAID".equals(jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,order)))throw new Conflict("REFUND_ORDER_NOT_PAID");var paid=jdbc.queryForMap("SELECT payment_id,amount_cents FROM trade_payment WHERE order_id=? FOR UPDATE",order);
  boolean shipped=!jdbc.queryForList("SELECT order_id FROM order_fulfillment WHERE order_id=? AND state IN ('SHIPPED','DELIVERED') FOR UPDATE",Long.class,order).isEmpty();jdbc.update("INSERT INTO trade_refund(order_id,refund_id,payment_id,amount_cents,return_state) VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE order_id=order_id",order,"refund_order_"+order,paid.get("payment_id"),paid.get("amount_cents"),shipped?"PENDING":"NOT_REQUIRED");return status(order,buyer);
 }
 @Transactional(readOnly=true) public View status(long order,long buyer){if(jdbc.queryForList("SELECT id FROM trade_order WHERE id=? AND buyer_id=?",Long.class,order,buyer).isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();var rows=jdbc.queryForList("SELECT * FROM trade_refund WHERE order_id=?",order);if(rows.isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();var r=rows.getFirst();return new View(Long.toString(order),r.get("refund_id").toString(),r.get("state").toString(),r.get("payment_id").toString(),r.get("amount_cents").toString());}
 @Transactional public View accept(JsonNode event,String hash){long order=Long.parseLong(event.path("orderId").textValue());var owners=jdbc.queryForList("SELECT buyer_id FROM trade_order WHERE id=?",Long.class,order);if(owners.isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();long buyer=owners.getFirst();lock(order,buyer);
  var rows=jdbc.queryForList("SELECT * FROM trade_refund WHERE order_id=? FOR UPDATE",order);if(rows.isEmpty())throw new Conflict("REFUND_NOT_REQUESTED");var r=rows.getFirst();
  if(!r.get("refund_id").equals(event.path("refundId").textValue())||!r.get("payment_id").equals(event.path("paymentId").textValue())||!r.get("amount_cents").toString().equals(event.path("amountCents").textValue())||!"CNY".equals(event.path("currency").textValue()))throw new Conflict("REFUND_DETAILS_MISMATCH");
  if(r.get("state").equals("SUCCEEDED")){if(!hash.equals(r.get("payload_hash"))||!r.get("event_id").equals(event.path("eventId").textValue()))throw new Conflict("REFUND_EVENT_CONFLICT");return status(order,buyer);}
  if(r.get("return_state").equals("NOT_REQUIRED"))inventory.release(order,"REFUND_SUCCEEDED_BEFORE_SHIPMENT");
  try{if(jdbc.update("UPDATE trade_refund SET state='SUCCEEDED',event_id=?,payload_hash=?,refunded_at=? WHERE order_id=? AND state='REQUESTED'",event.path("eventId").textValue(),hash,java.sql.Timestamp.from(java.time.Instant.parse(event.path("refundedAt").textValue())),order)!=1)throw new Conflict("REFUND_EVENT_CONFLICT");}catch(org.springframework.dao.DuplicateKeyException e){throw new Conflict("REFUND_EVENT_CONFLICT");}
  String id=UUID.randomUUID().toString(),payload;try{var eventBody=new TreeMap<String,Object>(Map.of("eventId",id,"schemaVersion",1,"eventType","REFUND_SUCCEEDED","aggregateId",Long.toString(order),"orderId",Long.toString(order),"version",3,"refundId",r.get("refund_id"),"amountCents",r.get("amount_cents").toString(),"currency","CNY","occurredAt",java.time.Instant.now().toString()));eventBody.put("traceId",dev.commerceflow.trade.identity.TraceIds.current());payload=json.writeValueAsString(eventBody);}catch(java.io.IOException e){throw new IllegalStateException(e);}
  jdbc.update("INSERT INTO trade_outbox(event_id,order_id,event_type,schema_version,payload) VALUES (?,?,'REFUND_SUCCEEDED',1,?)",id,order,payload);return status(order,buyer);
 }
}
