package dev.commerceflow.payment;
import java.util.*;
import java.time.Instant;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
@Service @Profile("provider")
public class ProviderIntents {
 public static class Invalid extends RuntimeException{}
 public static class Missing extends RuntimeException{}
 public static class Conflict extends RuntimeException{public final String code;Conflict(String code){this.code=code;}}
 public static class StringOnly extends JsonDeserializer<String>{public String deserialize(JsonParser p,DeserializationContext c)throws java.io.IOException{if(!p.hasToken(JsonToken.VALUE_STRING))throw JsonMappingException.from(p,"Expected string");return p.getText();}}
 public record Create(@JsonDeserialize(using=StringOnly.class) String orderId,@JsonDeserialize(using=StringOnly.class) String amountCents,@JsonDeserialize(using=StringOnly.class) String currency){}
 public record Receipt(String payload,String signature){}
 public record View(String id,String orderId,String amountCents,String currency,String state,Receipt receipt){}
 public record Created(View intent,boolean fresh){}
 private final JdbcTemplate jdbc;private final ProviderSignatures signer;private final ObjectMapper json;
 public ProviderIntents(JdbcTemplate jdbc,ProviderSignatures signer,ObjectMapper json){this.jdbc=jdbc;this.signer=signer;this.json=json;
  jdbc.queryForList("SELECT id,order_id,amount_cents,state,creation_token FROM provider_intent LIMIT 0");jdbc.queryForList("SELECT intent_id,payment_id,event_payload FROM provider_payment LIMIT 0");jdbc.queryForList("SELECT nonce,expires_epoch FROM provider_request_nonce LIMIT 0");}
 private void id(String id){if(id==null||!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}"))throw new Invalid();}
 private long positive(String s){if(s==null||!s.matches("[1-9][0-9]{0,18}"))throw new Invalid();try{return Long.parseLong(s);}catch(NumberFormatException e){throw new Invalid();}}
 private Map<String,Object> locked(String id){var rows=jdbc.queryForList("SELECT id,order_id,amount_cents,currency,state,creation_token FROM provider_intent WHERE id=? FOR UPDATE",id);if(rows.isEmpty())throw new Missing();return rows.getFirst();}
 private View view(Map<String,Object> row){String id=row.get("id").toString();Receipt receipt=null;if(row.get("state").equals("PAID")){String payload=jdbc.queryForObject("SELECT event_payload FROM provider_payment WHERE intent_id=? FOR UPDATE",String.class,id);receipt=new Receipt(payload,signer.event(payload));}
  return new View(id,row.get("order_id")==null?null:row.get("order_id").toString(),row.get("amount_cents")==null?null:row.get("amount_cents").toString(),(String)row.get("currency"),row.get("state").toString(),receipt);}
 @Transactional public Created create(String id,Create input){id(id);if(input==null)throw new Invalid();long order=positive(input.orderId()),amount=positive(input.amountCents());if(!"CNY".equals(input.currency()))throw new Invalid();String marker=UUID.randomUUID().toString();
  jdbc.update("INSERT INTO provider_intent(id,order_id,amount_cents,currency,state,creation_token) VALUES (?,?,?,'CNY','OPEN',?) ON DUPLICATE KEY UPDATE id=id",id,order,amount,marker);
  Map<String,Object> row;try{row=locked(id);}catch(Missing e){throw new Conflict("ORDER_INTENT_CONFLICT");}if(row.get("order_id")!=null&&(((Number)row.get("order_id")).longValue()!=order||((Number)row.get("amount_cents")).longValue()!=amount))throw new Conflict("INTENT_REQUEST_CONFLICT");
  return new Created(view(row),marker.equals(row.get("creation_token")));
 }
 @Transactional public View get(String id){id(id);return view(locked(id));}
 @Transactional public View close(String id){id(id);jdbc.update("INSERT INTO provider_intent(id,state,creation_token) VALUES (?,'CLOSED',?) ON DUPLICATE KEY UPDATE id=id",id,UUID.randomUUID().toString());var row=locked(id);
  if(row.get("state").equals("OPEN"))jdbc.update("UPDATE provider_intent SET state='CLOSED' WHERE id=? AND state='OPEN'",id);return view(locked(id));
 }
 @Transactional public View pay(String id){id(id);var row=locked(id);if(row.get("state").equals("CLOSED"))throw new Conflict("INTENT_CLOSED");if(row.get("state").equals("PAID"))return view(row);
  String payment=UUID.randomUUID().toString(),event=UUID.randomUUID().toString();String payload;
  try{payload=json.writeValueAsString(Map.of("eventId",event,"schemaVersion",1,"eventType","PAYMENT_SUCCEEDED","intentId",id,"paymentId",payment,"orderId",row.get("order_id").toString(),"amountCents",row.get("amount_cents").toString(),"currency","CNY","paidAt",Instant.now().toString()));}catch(JsonProcessingException e){throw new IllegalStateException(e);}
  if(jdbc.update("UPDATE provider_intent SET state='PAID' WHERE id=? AND state='OPEN'",id)!=1)throw new Conflict("INTENT_STATE_CONFLICT");
  jdbc.update("INSERT INTO provider_payment(intent_id,payment_id,event_payload) VALUES (?,?,?)",id,payment,payload);return view(locked(id));
 }
}
