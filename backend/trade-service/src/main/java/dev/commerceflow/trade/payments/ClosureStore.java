package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import dev.commerceflow.trade.inventory.OrderInventory;
import dev.commerceflow.trade.inventory.InventoryReservationSaga;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
@Service @Profile("database & payments")
public class ClosureStore {
 private final JdbcTemplate jdbc;private final OrderInventory inventory;
 private final InventoryReservationSaga saga;
 public ClosureStore(JdbcTemplate jdbc,OrderInventory inventory,InventoryReservationSaga saga){
  this.jdbc=jdbc;this.inventory=inventory;this.saga=saga;
 }
 private void lock(long order,long buyer){jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",Long.class,buyer);if(jdbc.queryForList("SELECT id FROM trade_order WHERE id=? AND buyer_id=? FOR UPDATE",Long.class,order,buyer).isEmpty())throw new dev.commerceflow.trade.catalog.CatalogTypes.Missing();}
 @Transactional public Prepared begin(long order,long buyer){lock(order,buyer);var row=jdbc.queryForMap("SELECT state,created_at FROM trade_order WHERE id=?",order);String state=row.get("state").toString();String amount=jdbc.queryForObject("SELECT payable_cents FROM price_snapshot WHERE order_id=? FOR UPDATE",String.class,order);
  if(state.equals("PENDING_PAYMENT")){if(((java.sql.Timestamp)row.get("created_at")).toInstant().isAfter(java.time.Instant.now().minusSeconds(900)))throw new Conflict("ORDER_NOT_EXPIRED");jdbc.update("UPDATE trade_order SET state='CLOSING' WHERE id=? AND state='PENDING_PAYMENT'",order);state="CLOSING";}
  if(state.equals("CLOSING"))jdbc.update("INSERT INTO trade_payment_attempt(order_id,intent_id,amount_cents,currency) VALUES (?,?,?,'CNY') ON DUPLICATE KEY UPDATE order_id=order_id",order,"pay_order_"+order,amount);
  return new Prepared(order,"pay_order_"+order,amount,state);
 }
 @Transactional public void finish(long order,long buyer){lock(order,buyer);String state=jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,order);if(state.equals("CLOSED"))return;if(!state.equals("CLOSING"))throw new Conflict("ORDER_NOT_CLOSING");
  if(saga.remote(order)){
   saga.enqueueEffect(order,buyer,InventoryReservationSaga.Purpose.CLOSE,
     java.util.Map.of("reason","PROVIDER_CONFIRMED_CLOSED"),java.util.Map.of(),null);
   return;
  }
  var price=jdbc.queryForMap("SELECT coupon_claim_id FROM price_snapshot WHERE order_id=? FOR UPDATE",order);Object coupon=price.get("coupon_claim_id");
  if(coupon!=null&&jdbc.update("UPDATE coupon_claim SET state='AVAILABLE',reserved_order=NULL WHERE id=? AND buyer_id=? AND state='RESERVED' AND reserved_order=?",coupon,buyer,order)!=1)throw new Conflict("CLOSURE_COUPON_CONFLICT");
  inventory.release(order,"PROVIDER_CONFIRMED_CLOSED");if(jdbc.update("UPDATE trade_order SET state='CLOSED' WHERE id=? AND state='CLOSING'",order)!=1)throw new Conflict("ORDER_NOT_CLOSING");
 }
}
