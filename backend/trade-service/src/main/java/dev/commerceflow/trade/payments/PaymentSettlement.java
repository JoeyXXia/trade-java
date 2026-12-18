package dev.commerceflow.trade.payments;
import java.util.*;
import java.sql.Timestamp;
import java.time.Instant;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import dev.commerceflow.trade.catalog.CatalogTypes.Missing;
import dev.commerceflow.trade.inventory.OrderInventory;
import dev.commerceflow.trade.inventory.InventoryReservationSaga;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database & payments")
public class PaymentSettlement {
 private final JdbcTemplate jdbc;private final ObjectMapper json;private final OrderInventory inventory;
 private final InventoryReservationSaga saga;
 public PaymentSettlement(JdbcTemplate jdbc,ObjectMapper json,OrderInventory inventory,InventoryReservationSaga saga){
  this.jdbc=jdbc;this.json=json;this.inventory=inventory;this.saga=saga;
 }
 @Transactional public Accepted accept(Event event,String hash){
  long order=Long.parseLong(event.orderId());var buyers=jdbc.queryForList("SELECT buyer_id FROM trade_order WHERE id=?",Long.class,order);if(buyers.isEmpty())throw new Missing();long buyer=buyers.getFirst();jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",Long.class,buyer);
  String state=jdbc.queryForObject("SELECT state FROM trade_order WHERE id=? FOR UPDATE",String.class,order);
  var attempts=jdbc.queryForList("SELECT intent_id,amount_cents,currency FROM trade_payment_attempt WHERE order_id=? FOR UPDATE",order);if(attempts.isEmpty())throw new Conflict("PAYMENT_NOT_PREPARED");var attempt=attempts.getFirst();
  var price=jdbc.queryForMap("SELECT payable_cents,coupon_claim_id FROM price_snapshot WHERE order_id=? FOR UPDATE",order);
  if(!event.intentId().equals(attempt.get("intent_id"))||!event.amountCents().equals(attempt.get("amount_cents").toString())||!event.amountCents().equals(price.get("payable_cents").toString())||!"CNY".equals(event.currency())||!"CNY".equals(attempt.get("currency")))throw new Conflict("PAYMENT_DETAILS_MISMATCH");
  var existing=jdbc.queryForList("SELECT payment_id,event_id,payload_hash FROM trade_payment WHERE order_id=? FOR UPDATE",order);
  if(state.equals("PAID")){if(existing.isEmpty()||!event.paymentId().equals(existing.getFirst().get("payment_id"))||!event.eventId().equals(existing.getFirst().get("event_id"))||!hash.equals(existing.getFirst().get("payload_hash")))throw new Conflict("PAYMENT_EVENT_CONFLICT");return new Accepted(event.orderId(),"PAID",true);}
  if((!state.equals("PENDING_PAYMENT")&&!state.equals("CLOSING"))||!existing.isEmpty())throw new Conflict("ORDER_NOT_PAYABLE");
  if(price.get("coupon_claim_id")!=null){var claims=jdbc.queryForList("SELECT state,reserved_order FROM coupon_claim WHERE id=? AND buyer_id=? FOR UPDATE",price.get("coupon_claim_id"),buyer);if(claims.isEmpty()||!claims.getFirst().get("state").equals("RESERVED")||((Number)claims.getFirst().get("reserved_order")).longValue()!=order)throw new Conflict("PAYMENT_COUPON_CONFLICT");}
  boolean held=saga.remote(order)?saga.heldForPayment(order):inventory.lockReservedHold(order,buyer);
  if(!held)throw new Conflict("PAYMENT_STOCK_CONFLICT");
  if(price.get("coupon_claim_id")!=null&&jdbc.update("UPDATE coupon_claim SET state='USED' WHERE id=? AND state='RESERVED'",price.get("coupon_claim_id"))!=1)throw new Conflict("PAYMENT_COUPON_CONFLICT");
  try{jdbc.update("INSERT INTO trade_payment(order_id,intent_id,payment_id,event_id,amount_cents,currency,payload_hash,paid_at) VALUES (?,?,?,?,?,'CNY',?,?)",order,event.intentId(),event.paymentId(),event.eventId(),event.amountCents(),hash,Timestamp.from(Instant.parse(event.paidAt())));}catch(org.springframework.dao.DuplicateKeyException e){throw new Conflict("PAYMENT_EVENT_CONFLICT");}
  if(jdbc.update("UPDATE trade_order SET state='PAID' WHERE id=? AND state IN ('PENDING_PAYMENT','CLOSING')",order)!=1)throw new Conflict("ORDER_NOT_PAYABLE");
  String id=UUID.randomUUID().toString();
  dev.commerceflow.trade.messaging.OutboxEvents.append(jdbc,json,order,id,"ORDER_PAID",Map.of("paymentId",event.paymentId(),"payableCents",event.amountCents(),"currency","CNY"));return new Accepted(event.orderId(),"PAID",false);
 }
}
