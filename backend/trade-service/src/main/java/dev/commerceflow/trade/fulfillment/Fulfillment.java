package dev.commerceflow.trade.fulfillment;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import dev.commerceflow.trade.inventory.InventoryReservations;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database")
public class Fulfillment {
 private final JdbcTemplate jdbc;private final InventoryReservations inventory;private final com.fasterxml.jackson.databind.ObjectMapper json;
 public Fulfillment(JdbcTemplate jdbc,InventoryReservations inventory,com.fasterxml.jackson.databind.ObjectMapper json){this.jdbc=jdbc;this.inventory=inventory;this.json=json;jdbc.queryForList("SELECT order_id FROM order_fulfillment LIMIT 0");}
 public record Input(String eventId){}
 public record View(String orderId,String state,String trackingId){}
 @Transactional public View get(long order,long buyer){if(jdbc.queryForList("SELECT id FROM trade_order WHERE id=? AND buyer_id=?",Long.class,order,buyer).isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();return view(order);}
 private View view(long order){var rows=jdbc.queryForList("SELECT state,tracking_id FROM order_fulfillment WHERE order_id=? FOR UPDATE",order);return rows.isEmpty()?new View(Long.toString(order),"NOT_PICKED",null):new View(Long.toString(order),rows.getFirst().get("state").toString(),(String)rows.getFirst().get("tracking_id"));}
 @Transactional public View advance(long order,long actor,String kind,String event,boolean buyerOnly){
  if(event==null||!event.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")||!Set.of("PICKED","SHIPPED","DELIVERED").contains(kind))throw new Invalid();
  var owners=jdbc.queryForList("SELECT buyer_id FROM trade_order WHERE id=?",Long.class,order);if(owners.isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();long buyer=owners.getFirst();jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",Long.class,buyer);var row=jdbc.queryForMap("SELECT buyer_id,state FROM trade_order WHERE id=? FOR UPDATE",order);
  if(buyerOnly&&buyer!=actor)throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();if(!row.get("state").equals("PAID"))throw new Conflict("FULFILLMENT_NOT_PAID");
  var old=jdbc.queryForList("SELECT order_id,kind FROM fulfillment_event WHERE event_id=? FOR UPDATE",event);if(!old.isEmpty()){if(((Number)old.getFirst().get("order_id")).longValue()!=order||!old.getFirst().get("kind").equals(kind))throw new Conflict("LOGISTICS_EVENT_CONFLICT");return view(order);}
  var current=view(order);if(kind.equals("PICKED")&&!current.state().equals("NOT_PICKED"))return current;if(kind.equals("SHIPPED")&&Set.of("SHIPPED","DELIVERED").contains(current.state()))return current;if(kind.equals("DELIVERED")&&current.state().equals("DELIVERED"))return current;
  if(!kind.equals("DELIVERED")&&!jdbc.queryForList("SELECT order_id FROM trade_refund WHERE order_id=? FOR UPDATE",Long.class,order).isEmpty())throw new Conflict("REFUND_BLOCKS_FULFILLMENT");
  if(kind.equals("PICKED"))jdbc.update("INSERT INTO order_fulfillment(order_id,state) VALUES (?,'PICKED')",order);
  else if(kind.equals("SHIPPED")){if(!current.state().equals("PICKED"))throw new Conflict("ORDER_NOT_PICKED");inventory.ship(order,actor);jdbc.update("UPDATE order_fulfillment SET state='SHIPPED',tracking_id=? WHERE order_id=? AND state='PICKED'","CF_SIM_"+order,order);}
  else{if(!current.state().equals("SHIPPED"))throw new Conflict("ORDER_NOT_SHIPPED");jdbc.update("UPDATE order_fulfillment SET state='DELIVERED' WHERE order_id=? AND state='SHIPPED'",order);}
  try{jdbc.update("INSERT INTO fulfillment_event(event_id,order_id,kind,actor_id) VALUES (?,?,?,?)",event,order,kind,actor);}catch(org.springframework.dao.DuplicateKeyException ex){throw new Conflict("LOGISTICS_EVENT_CONFLICT");}
  if(!kind.equals("PICKED")){String payload;try{payload=json.writeValueAsString(Map.of("eventId",event,"schemaVersion",1,"orderId",Long.toString(order),"aggregateId",Long.toString(order),"eventType","ORDER_"+kind,"trackingId","CF_SIM_"+order,"occurredAt",java.time.Instant.now().toString(),"traceId",dev.commerceflow.trade.identity.TraceIds.current()));}catch(java.io.IOException ex){throw new IllegalStateException(ex);}jdbc.update("INSERT INTO trade_outbox(event_id,order_id,event_type,schema_version,payload) VALUES (?,?,?,1,?)",event,order,"ORDER_"+kind,payload);}
  return view(order);
 }
}
