package dev.commerceflow.payment;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import static dev.commerceflow.payment.ProviderIntents.*;
@Service @Profile("provider")
public class ProviderRefunds {
 private final JdbcTemplate jdbc;private final ObjectMapper json;private final ProviderSignatures signatures;
 public ProviderRefunds(JdbcTemplate jdbc,ObjectMapper json,ProviderSignatures signatures){this.jdbc=jdbc;this.json=json;this.signatures=signatures;jdbc.queryForList("SELECT id FROM provider_refund LIMIT 0");}
 public record Input(@com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=StringOnly.class) String intentId,@com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=StringOnly.class) String paymentId,@com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=StringOnly.class) String amountCents,@com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=StringOnly.class) String currency){}
 public record View(String id,String state,Receipt receipt){}
 @Transactional public View create(String id,Input input){if(id==null||!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")||input==null||input.intentId()==null||input.paymentId()==null||input.amountCents()==null||!"CNY".equals(input.currency()))throw new Invalid();
  var rows=jdbc.queryForList("SELECT order_id,amount_cents,state FROM provider_intent WHERE id=? FOR UPDATE",input.intentId());if(rows.isEmpty())throw new Missing();var intent=rows.getFirst();
  var payments=jdbc.queryForList("SELECT payment_id FROM provider_payment WHERE intent_id=? FOR UPDATE",String.class,input.intentId());
  if(!intent.get("state").equals("PAID")||payments.isEmpty()||!payments.getFirst().equals(input.paymentId())||!intent.get("amount_cents").toString().equals(input.amountCents()))throw new Conflict("REFUND_DETAILS_MISMATCH");
  var existing=jdbc.queryForList("SELECT id FROM provider_refund WHERE intent_id=? FOR UPDATE",String.class,input.intentId());if(!existing.isEmpty()){if(!existing.getFirst().equals(id))throw new Conflict("REFUND_ID_CONFLICT");return get(id);}
  String payload;try{payload=json.writeValueAsString(Map.of("eventId",UUID.randomUUID().toString(),"schemaVersion",1,"eventType","REFUND_SUCCEEDED","refundId",id,"orderId",intent.get("order_id").toString(),"paymentId",input.paymentId(),"amountCents",input.amountCents(),"currency","CNY","refundedAt",java.time.Instant.now().toString()));}catch(java.io.IOException e){throw new IllegalStateException(e);}
  try{jdbc.update("INSERT INTO provider_refund(id,intent_id,payment_id,amount_cents,event_payload) VALUES (?,?,?,?,?)",id,input.intentId(),input.paymentId(),input.amountCents(),payload);}catch(org.springframework.dao.DuplicateKeyException e){throw new Conflict("REFUND_ID_CONFLICT");}return get(id);
 }
 @Transactional(readOnly=true) public View get(String id){var values=jdbc.queryForList("SELECT event_payload FROM provider_refund WHERE id=?",String.class,id);if(values.isEmpty())throw new Missing();String raw=values.getFirst();return new View(id,"SUCCEEDED",new Receipt(raw,signatures.event(raw)));}
}

