package dev.commerceflow.trade.fulfillment;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import dev.commerceflow.trade.inventory.OrderInventory;
import dev.commerceflow.trade.inventory.InventoryReservationSaga;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database")
public class ReturnReceipts {
 private final JdbcTemplate jdbc;private final OrderInventory inventory;private final com.fasterxml.jackson.databind.ObjectMapper json;
 private final InventoryReservationSaga saga;
 public ReturnReceipts(JdbcTemplate jdbc,OrderInventory inventory,com.fasterxml.jackson.databind.ObjectMapper json,InventoryReservationSaga saga){
  this.jdbc=jdbc;this.inventory=inventory;this.json=json;this.saga=saga;
 }
 @Transactional public Map<String,Object> receive(long order,long actor,String event){if(event==null||!event.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))throw new Invalid();var owners=jdbc.queryForList("SELECT buyer_id FROM trade_order WHERE id=?",Long.class,order);if(owners.isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",Long.class,owners.getFirst());jdbc.queryForList("SELECT id FROM trade_order WHERE id=? FOR UPDATE",Long.class,order);
  var shipping=jdbc.queryForList("SELECT state FROM order_fulfillment WHERE order_id=? FOR UPDATE",String.class,order);var rows=jdbc.queryForList("SELECT state,return_state FROM trade_refund WHERE order_id=? FOR UPDATE",order);if(shipping.isEmpty()||!Set.of("SHIPPED","DELIVERED").contains(shipping.getFirst())||rows.isEmpty()||!rows.getFirst().get("state").equals("SUCCEEDED"))throw new Conflict("RETURN_NOT_READY");
  var used=jdbc.queryForList("SELECT order_id FROM return_receipt WHERE event_id=? FOR UPDATE",Long.class,event);if(!used.isEmpty()&&used.getFirst()!=order)throw new Conflict("RETURN_EVENT_CONFLICT");if(rows.getFirst().get("return_state").equals("RECEIVED"))return Map.of("orderId",Long.toString(order),"returnState","RECEIVED");if(!rows.getFirst().get("return_state").equals("PENDING"))throw new Conflict("RETURN_NOT_READY");
  if(saga.remote(order)){
   saga.enqueueEffect(order,owners.getFirst(),InventoryReservationSaga.Purpose.RETURN,Map.of("actorId",Long.toString(actor)),
     Map.of("eventId",event,"actor",Long.toString(actor)),event);
   return Map.of("orderId",Long.toString(order),"returnState","PENDING");
  }
  inventory.returned(order,actor);try{jdbc.update("INSERT INTO return_receipt(order_id,event_id,actor_id) VALUES (?,?,?)",order,event,actor);}catch(org.springframework.dao.DuplicateKeyException e){throw new Conflict("RETURN_EVENT_CONFLICT");}if(jdbc.update("UPDATE trade_refund SET return_state='RECEIVED' WHERE order_id=? AND state='SUCCEEDED' AND return_state='PENDING'",order)!=1)throw new Conflict("RETURN_NOT_READY");
  dev.commerceflow.trade.messaging.OutboxEvents.append(jdbc,json,order,event,"ORDER_RETURNED",Map.of());return Map.of("orderId",Long.toString(order),"returnState","RECEIVED");
 }
 @Transactional public Map<String,Object> timeline(long order,long actor,boolean operator){var owners=jdbc.queryForList("SELECT buyer_id FROM trade_order WHERE id=?",Long.class,order);if(owners.isEmpty()||(!operator&&owners.getFirst()!=actor))throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",Long.class,owners.getFirst());var o=jdbc.queryForMap("SELECT id,state,created_at FROM trade_order WHERE id=? FOR UPDATE",order);var price=jdbc.queryForMap("SELECT payable_cents FROM price_snapshot WHERE order_id=? FOR UPDATE",order);var shipping=jdbc.queryForList("SELECT state,tracking_id FROM order_fulfillment WHERE order_id=? FOR UPDATE",order);var refund=jdbc.queryForList("SELECT state,refund_id,amount_cents,return_state FROM trade_refund WHERE order_id=? FOR UPDATE",order);
  if(!refund.isEmpty())refund.getFirst().put("amount_cents",refund.getFirst().get("amount_cents").toString());return Map.of("orderId",Long.toString(order),"state",o.get("state"),"payableCents",price.get("payable_cents").toString(),"createdAt",o.get("created_at").toString(),"fulfillment",shipping.isEmpty()?Map.of("state","NOT_PICKED"):shipping.getFirst(),"refund",refund.isEmpty()?Map.of("state","NONE","return_state","NOT_REQUIRED"):refund.getFirst(),"events",jdbc.queryForList("SELECT event_type,created_at FROM trade_outbox WHERE order_id=? ORDER BY created_at,event_id FOR UPDATE",order));
 }
}
