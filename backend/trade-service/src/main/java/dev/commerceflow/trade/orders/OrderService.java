package dev.commerceflow.trade.orders;
import java.util.*;
import java.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.pricing.*;
import dev.commerceflow.trade.inventory.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static dev.commerceflow.trade.catalog.CatalogTypes.number;
import dev.commerceflow.trade.catalog.CatalogTypes.Invalid;
import dev.commerceflow.trade.catalog.CatalogTypes.Missing;
import static dev.commerceflow.trade.orders.OrderTypes.*;

@Service @Profile("database") @PreAuthorize("hasRole('BUYER')")
public class OrderService {
 private final JdbcTemplate jdbc;private final PricingService pricing;private final InventoryReservations inventory;private final ObjectMapper json;
 public OrderService(JdbcTemplate jdbc,PricingService pricing,InventoryReservations inventory,ObjectMapper json){this.jdbc=jdbc;this.pricing=pricing;this.inventory=inventory;this.json=json;
  jdbc.queryForList("SELECT id,buyer_id,address FROM trade_order LIMIT 0");jdbc.queryForList("SELECT buyer_id,operation,request_key FROM order_request LIMIT 0");jdbc.queryForList("SELECT event_id,payload FROM trade_outbox LIMIT 0");}
 private long actor(){return Long.parseLong(((JwtAuthenticationToken)SecurityContextHolder.getContext().getAuthentication()).getToken().getSubject());}
 private String encode(Object value){try{return json.writeValueAsString(value);}catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}}
 private Create canonical(Create input){
  if(input==null||input.pricing()==null||input.receiver()==null||input.address()==null||input.receiver().isBlank()||input.address().isBlank()||input.receiver().length()>64||input.address().length()>500)throw new Invalid();
  var p=input.pricing();if(p.items()==null||p.items().isEmpty()||p.items().size()>50)throw new Invalid();
  var items=new TreeMap<Long,PricingTypes.Item>();for(var i:p.items()){if(i==null||i.quantity()==null||i.quantity()<1||i.quantity()>999)throw new Invalid();long sku=number(i.skuId(),true);if(items.putIfAbsent(sku,new PricingTypes.Item(Long.toString(sku),i.quantity()))!=null)throw new Invalid();}
  if(p.couponClaimId()!=null)number(p.couponClaimId(),true);
  return new Create(new PricingTypes.Request(List.copyOf(items.values()),p.couponClaimId()),input.receiver().strip(),input.address().strip());
 }
 @Transactional public Result create(String key,Create input){
  if(key==null||!key.matches("[A-Za-z0-9_-]{8,128}"))throw new Invalid();var normalized=canonical(input);long user=actor();
  // Acquire exclusive user lock first; do not upgrade the inventory module's shared user lock later.
  if(jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND role='BUYER' FOR UPDATE",Long.class,user).isEmpty())throw new Missing();
  String digest;try{digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encode(normalized).getBytes(java.nio.charset.StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
  var existing=jdbc.queryForList("SELECT request_hash,order_id FROM order_request WHERE buyer_id=? AND operation='CREATE_ORDER' AND request_key=? FOR UPDATE",user,key);
  if(!existing.isEmpty()){if(!digest.equals(existing.getFirst().get("request_hash")))throw new OrderTypes.Conflict();return new Result(view(((Number)existing.getFirst().get("order_id")).longValue(),user,true),true);}
  var generated=new GeneratedKeyHolder();jdbc.update(c->{var p=c.prepareStatement("INSERT INTO trade_order(buyer_id,receiver,address) VALUES (?,?,?)",java.sql.Statement.RETURN_GENERATED_KEYS);p.setLong(1,user);p.setString(2,normalized.receiver());p.setString(3,normalized.address());return p;},generated);
  long order=Objects.requireNonNull(generated.getKey()).longValue();
  var price=pricing.reserve(order,user,normalized.pricing());
  inventory.reserve(order,user,normalized.pricing().items().stream().map(i->new InventoryTypes.Line(Long.parseLong(i.skuId()),i.quantity())).toList());
  jdbc.update("INSERT INTO order_request(buyer_id,operation,request_key,request_hash,order_id) VALUES (?,'CREATE_ORDER',?,?,?)",user,key,digest,order);
  String event=UUID.randomUUID().toString();
  jdbc.update("INSERT INTO trade_outbox(event_id,order_id,event_type,schema_version,payload) VALUES (?,?,'ORDER_CREATED',1,?)",event,order,encode(Map.of("eventId",event,"schemaVersion",1,"orderId",Long.toString(order),"aggregateId",Long.toString(order),"version",1,"occurredAt",java.time.Instant.now().toString(),"traceId",dev.commerceflow.trade.identity.TraceIds.current(),"eventType","ORDER_CREATED","currency","CNY","payableCents",price.payableCents())));
  return new Result(view(order,user,true),false);
 }
 @Transactional(readOnly=true) public View get(long id){return view(id,actor(),false);}
 private View view(long id,long user,boolean lock){
  var rows=jdbc.queryForList("SELECT id,state,receiver,address,created_at FROM trade_order WHERE id=? AND buyer_id=?"+(lock?" FOR UPDATE":""),id,user);if(rows.isEmpty())throw new Missing();var row=rows.getFirst();
  var amounts=jdbc.queryForMap("SELECT subtotal_cents,discount_cents,shipping_cents,payable_cents FROM price_snapshot WHERE order_id=?"+(lock?" FOR UPDATE":""),id);
  var lines=jdbc.query("SELECT sku_id,sku_name,unit_price_cents,quantity,product_version FROM price_snapshot_line WHERE order_id=? ORDER BY sku_id"+(lock?" FOR UPDATE":""),(r,n)->new PricingTypes.Line(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getString(5)),id);
  var price=new PricingTypes.Price(amounts.get("subtotal_cents").toString(),amounts.get("discount_cents").toString(),amounts.get("shipping_cents").toString(),amounts.get("payable_cents").toString(),"CNY",List.copyOf(lines));
  return new View(Long.toString(id),row.get("state").toString(),row.get("receiver").toString(),row.get("address").toString(),((java.sql.Timestamp)row.get("created_at")).toInstant().toString(),price);
 }
}
