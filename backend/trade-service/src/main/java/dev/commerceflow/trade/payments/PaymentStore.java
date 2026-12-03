package dev.commerceflow.trade.payments;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static dev.commerceflow.trade.payments.PaymentTypes.*;
import dev.commerceflow.trade.catalog.CatalogTypes.Missing;
@Service @Profile("database & payments")
public class PaymentStore {
 private final JdbcTemplate jdbc;
 public PaymentStore(JdbcTemplate jdbc){this.jdbc=jdbc;jdbc.queryForList("SELECT order_id,intent_id FROM trade_payment_attempt LIMIT 0");jdbc.queryForList("SELECT order_id,payment_id,payload_hash FROM trade_payment LIMIT 0");}
 @Transactional public Prepared prepare(long order,long buyer){
  if(jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND role='BUYER' FOR UPDATE",Long.class,buyer).isEmpty())throw new Missing();
  var rows=jdbc.queryForList("SELECT state FROM trade_order WHERE id=? AND buyer_id=? FOR UPDATE",order,buyer);if(rows.isEmpty())throw new Missing();String state=rows.getFirst().get("state").toString();
  if(!state.equals("PENDING_PAYMENT")&&!state.equals("PAID"))throw new Conflict("ORDER_NOT_PAYABLE");
  String amount=jdbc.queryForObject("SELECT payable_cents FROM price_snapshot WHERE order_id=? FOR UPDATE",String.class,order),intent="pay_order_"+order;
  jdbc.update("INSERT INTO trade_payment_attempt(order_id,intent_id,amount_cents,currency) VALUES (?,?,?,'CNY') ON DUPLICATE KEY UPDATE order_id=order_id",order,intent,amount);
  var row=jdbc.queryForMap("SELECT intent_id,amount_cents FROM trade_payment_attempt WHERE order_id=? FOR UPDATE",order);if(!intent.equals(row.get("intent_id"))||!amount.equals(row.get("amount_cents").toString()))throw new Conflict("PAYMENT_MAPPING_CONFLICT");
  return new Prepared(order,intent,amount,state);
 }
 @Transactional(readOnly=true) public Status status(long order,long buyer){var rows=jdbc.queryForList("SELECT o.state,p.payable_cents FROM trade_order o JOIN price_snapshot p ON p.order_id=o.id WHERE o.id=? AND o.buyer_id=?",order,buyer);if(rows.isEmpty())throw new Missing();var ids=jdbc.queryForList("SELECT payment_id FROM trade_payment WHERE order_id=?",String.class,order);return new Status(Long.toString(order),"pay_order_"+order,rows.getFirst().get("state").toString(),rows.getFirst().get("payable_cents").toString(),ids.isEmpty()?null:ids.getFirst());}
}
