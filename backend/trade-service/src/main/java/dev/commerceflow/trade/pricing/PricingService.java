package dev.commerceflow.trade.pricing;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import dev.commerceflow.trade.catalog.CatalogAvailability;
import static dev.commerceflow.trade.catalog.CatalogTypes.*;
import static dev.commerceflow.trade.pricing.PricingTypes.*;
import dev.commerceflow.trade.pricing.PricingTypes.Conflict;

@Service @Profile("database")
public class PricingService {
    private final JdbcTemplate jdbc;
    private final CatalogAvailability catalog;
    public PricingService(JdbcTemplate jdbc,CatalogAvailability catalog){this.jdbc=jdbc;this.catalog=catalog;
        jdbc.queryForList("SELECT id,issued FROM coupon_campaign LIMIT 0");jdbc.queryForList("SELECT id,reserved_order FROM coupon_claim LIMIT 0");
        jdbc.queryForList("SELECT order_id,payable_cents FROM price_snapshot LIMIT 0");jdbc.queryForList("SELECT order_id,sku_id FROM price_snapshot_line LIMIT 0");}
    long actor(){return Long.parseLong(((JwtAuthenticationToken)SecurityContextHolder.getContext().getAuthentication()).getToken().getSubject());}
    private void buyer(long buyer){if(buyer<=0)throw new Invalid();if(jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND role='BUYER' FOR SHARE",Long.class,buyer).isEmpty())throw new Missing();}
    @Transactional @PreAuthorize("hasRole('ADMIN')")
    public String create(Campaign input){
        long threshold=number(input.thresholdCents(),true),discount=number(input.discountCents(),true);
        Instant expiry;try{expiry=Instant.parse(input.expiresAt());}catch(RuntimeException e){throw new Invalid();}
        if(discount>threshold||input.supply()==null||input.supply()<1||input.supply()>1000000||!expiry.isAfter(Instant.now())||expiry.isAfter(Instant.parse("2038-01-01T00:00:00Z")))throw new Invalid();
        // Generated key is retrieved on the same JDBC connection, never by MAX(id).
        var keys=new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(c->{var p=c.prepareStatement("INSERT INTO coupon_campaign(title,threshold_cents,discount_cents,supply,expires_at,created_by) VALUES (?,?,?,?,?,?)",java.sql.Statement.RETURN_GENERATED_KEYS);
            p.setString(1,input.title().trim());p.setLong(2,threshold);p.setLong(3,discount);p.setInt(4,input.supply());p.setTimestamp(5,Timestamp.from(expiry));p.setLong(6,actor());return p;},keys);
        return Objects.requireNonNull(keys.getKey()).toString();
    }
    @Transactional @PreAuthorize("hasRole('BUYER')")
    public Claim claim(long campaignId){
        long user=actor();buyer(user);
        var campaigns=jdbc.queryForList("SELECT id FROM coupon_campaign WHERE id=? FOR UPDATE",Long.class,campaignId);if(campaigns.isEmpty())throw new Missing();
        var existing=jdbc.query("SELECT id,campaign_id,state FROM coupon_claim WHERE campaign_id=? AND buyer_id=? FOR UPDATE",(r,n)->new Claim(r.getString(1),r.getString(2),r.getString(3)),campaignId,user);
        if(!existing.isEmpty())return existing.getFirst();
        if(jdbc.update("UPDATE coupon_campaign SET issued=issued+1 WHERE id=? AND issued<supply AND expires_at>CURRENT_TIMESTAMP(6)",campaignId)!=1)throw new Conflict("COUPON_UNAVAILABLE");
        jdbc.update("INSERT INTO coupon_claim(campaign_id,buyer_id) VALUES (?,?)",campaignId,user);
        return jdbc.queryForObject("SELECT id,campaign_id,state FROM coupon_claim WHERE campaign_id=? AND buyer_id=?",(r,n)->new Claim(r.getString(1),r.getString(2),r.getString(3)),campaignId,user);
    }
    private List<Item> canonical(Request input){
        if(input==null||input.items()==null||input.items().isEmpty()||input.items().size()>50)throw new Invalid();
        var sorted=new TreeMap<Long,Item>();
        for(var i:input.items()){if(i==null||i.quantity()==null||i.quantity()<1||i.quantity()>999)throw new Invalid();long sku=number(i.skuId(),true);if(sorted.putIfAbsent(sku,i)!=null)throw new Invalid();}
        if(input.couponClaimId()!=null)number(input.couponClaimId(),true);return List.copyOf(sorted.values());
    }
    private Price calculate(long user,Request input,List<Item> items,boolean reserve,long order){
        Long claim=input.couponClaimId()==null?null:number(input.couponClaimId(),true);
        Map<String,Object> coupon=null;
        // Immutable parent lookup, then campaign -> claim, matching the claim endpoint's lock order.
        if(claim!=null){
            var parents=jdbc.queryForList("SELECT campaign_id FROM coupon_claim WHERE id=? AND buyer_id=?",Long.class,claim,user);if(parents.isEmpty())throw new Missing();
            coupon=jdbc.queryForMap("SELECT threshold_cents,discount_cents,expires_at>CURRENT_TIMESTAMP(6) AS valid FROM coupon_campaign WHERE id=? FOR SHARE",parents.getFirst());
            var states=jdbc.queryForList("SELECT state FROM coupon_claim WHERE id=? AND buyer_id=? FOR UPDATE",String.class,claim,user);
            if(states.isEmpty())throw new Missing();if(!states.getFirst().equals("AVAILABLE"))throw new Conflict("COUPON_UNAVAILABLE");
            if(((Number)coupon.get("valid")).intValue()!=1)throw new Conflict("COUPON_EXPIRED");
        }
        var parents=new TreeSet<Long>();for(var i:items){var ids=jdbc.queryForList("SELECT product_id FROM catalog_sku WHERE id=?",Long.class,number(i.skuId(),true));if(ids.isEmpty())throw new Missing();parents.add(ids.getFirst());}
        for(long parent:parents)jdbc.queryForList("SELECT id FROM catalog_product WHERE id=? FOR UPDATE",Long.class,parent);
        long subtotal=0;var lines=new ArrayList<Line>();
        try{for(var i:items){var q=catalog.requireSellable(number(i.skuId(),true),i.quantity());subtotal=Math.addExact(subtotal,Long.parseLong(q.totalCents()));lines.add(new Line(q.skuId(),q.name(),q.unitPriceCents(),q.quantity(),q.productVersion()));}
            long discount=0;if(coupon!=null){if(subtotal<((Number)coupon.get("threshold_cents")).longValue())throw new Conflict("COUPON_THRESHOLD");discount=((Number)coupon.get("discount_cents")).longValue();}
            long payable=Math.addExact(Math.subtractExact(subtotal,discount),1000);
            if(reserve&&claim!=null&&jdbc.update("UPDATE coupon_claim SET state='RESERVED',reserved_order=? WHERE id=? AND buyer_id=? AND state='AVAILABLE'",order,claim,user)!=1)throw new Conflict("COUPON_UNAVAILABLE");
            return new Price(Long.toString(subtotal),Long.toString(discount),"1000",Long.toString(payable),"CNY",List.copyOf(lines));
        }catch(ArithmeticException e){throw new Invalid();}
    }
    @Transactional @PreAuthorize("hasRole('BUYER')")
    public Price preview(Request input){long user=actor();buyer(user);return calculate(user,input,canonical(input),false,0);}
    // Trusted future order coordinator only. No public order ID/buyer ID reservation endpoint.
    @Transactional(propagation=Propagation.MANDATORY)
    public Price reserve(long order,long user,Request input){
        if(order<=0||user<=0)throw new Invalid();
        if(jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND role='BUYER' FOR UPDATE",Long.class,user).isEmpty())throw new Missing();
        var items=canonical(input);
        StringBuilder raw=new StringBuilder(user+"|"+input.couponClaimId());for(var i:items)raw.append('|').append(i.skuId()).append(':').append(i.quantity());
        String hash;try{hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toString().getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
        // Serialize same-order requests before locking coupon/catalog, without temporary invalid money rows.
        var existing=jdbc.queryForList("SELECT buyer_id,request_hash FROM price_snapshot WHERE order_id=? FOR UPDATE",order);
        if(!existing.isEmpty()){if(((Number)existing.getFirst().get("buyer_id")).longValue()!=user||!hash.equals(existing.getFirst().get("request_hash")))throw new Conflict("PRICE_REQUEST_CONFLICT");return snapshot(order);}
        var price=calculate(user,input,items,true,order);
        try{jdbc.update("INSERT INTO price_snapshot(order_id,buyer_id,coupon_claim_id,request_hash,subtotal_cents,discount_cents,shipping_cents,payable_cents) VALUES (?,?,?,?,?,?,?,?)",order,user,input.couponClaimId(),hash,price.subtotalCents(),price.discountCents(),price.shippingCents(),price.payableCents());}
        catch(org.springframework.dao.DuplicateKeyException e){throw new Conflict("PRICE_REQUEST_CONFLICT");}
        for(var line:price.lines())jdbc.update("INSERT INTO price_snapshot_line(order_id,sku_id,sku_name,unit_price_cents,quantity,product_version) VALUES (?,?,?,?,?,?)",order,line.skuId(),line.name(),line.unitPriceCents(),line.quantity(),line.productVersion());
        return price;
    }
    private Price snapshot(long order){var p=jdbc.queryForMap("SELECT subtotal_cents,discount_cents,shipping_cents,payable_cents FROM price_snapshot WHERE order_id=? FOR UPDATE",order);
        var lines=jdbc.query("SELECT sku_id,sku_name,unit_price_cents,quantity,product_version FROM price_snapshot_line WHERE order_id=? ORDER BY sku_id FOR UPDATE",(r,n)->new Line(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),r.getString(5)),order);
        return new Price(p.get("subtotal_cents").toString(),p.get("discount_cents").toString(),p.get("shipping_cents").toString(),p.get("payable_cents").toString(),"CNY",List.copyOf(lines));}
}
