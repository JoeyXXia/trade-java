package dev.commerceflow.trade.inventory;

import java.util.*;
import dev.commerceflow.trade.catalog.CatalogAvailability;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import static dev.commerceflow.trade.inventory.InventoryTypes.*;

// Internal application API: order ID and buyer ID must come from the trusted order coordinator.
// No HTTP reserve/release endpoint exists until real order ownership/state can be checked.
@Service @Profile("database")
public class InventoryReservations {
    private final JdbcTemplate jdbc;
    private final InventoryStore store;
    private final CatalogAvailability catalog;
    public InventoryReservations(JdbcTemplate jdbc,InventoryStore store,CatalogAvailability catalog){this.jdbc=jdbc;this.store=store;this.catalog=catalog;}
    @Transactional(propagation=Propagation.MANDATORY)
    public Reservation reserve(long orderId,long buyerId,List<Line> input) {
        if(orderId<=0 || buyerId<=0)throw new Invalid();
        var lines=canonical(input);String hash=digest(buyerId,lines);
        if(jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE FOR SHARE",Long.class,buyerId).isEmpty())throw new Conflict("INVENTORY_BUYER_UNAVAILABLE");
        String marker=UUID.randomUUID().toString();
        // The marker distinguishes insertion from retry without relying on driver affected-row mode.
        jdbc.update("INSERT INTO inventory_reservation(order_id,buyer_id,request_hash,creation_token) VALUES (?,?,?,?) ON DUPLICATE KEY UPDATE order_id=order_id",orderId,buyerId,hash,marker);
        var head=jdbc.queryForMap("SELECT buyer_id,request_hash,creation_token,state FROM inventory_reservation WHERE order_id=? FOR UPDATE",orderId);
        if(((Number)head.get("buyer_id")).longValue()!=buyerId || !hash.equals(head.get("request_hash")))throw new Conflict("INVENTORY_REQUEST_CONFLICT");
        if(!marker.equals(head.get("creation_token")))return store.reservation(orderId);

        // All product parents first, then SKU IDs, then inventory IDs, each in ascending order.
        var products=new TreeSet<Long>();
        for(var line:lines){
            var parents=jdbc.queryForList("SELECT product_id FROM catalog_sku WHERE id=?",Long.class,line.skuId());
            if(parents.isEmpty())throw new Missing();products.add(parents.getFirst());
        }
        for(long product:products)jdbc.queryForList("SELECT id FROM catalog_product WHERE id=? FOR UPDATE",Long.class,product);
        for(var line:lines)catalog.requireSellable(line.skuId(),line.quantity());
        for(var line:lines){
            var before=store.stock(line.skuId(),true);
            if(before.version()==Long.MAX_VALUE)throw new Conflict("INVENTORY_VERSION_EXHAUSTED");
            int changed=jdbc.update("UPDATE inventory_stock SET reserved=reserved+?,version=version+1 WHERE sku_id=? AND physical-reserved>=? AND version<?",
                line.quantity(),line.skuId(),line.quantity(),Long.MAX_VALUE);
            if(changed!=1)throw new Conflict("INSUFFICIENT_STOCK");
            jdbc.update("INSERT INTO inventory_reservation_line(order_id,sku_id,quantity) VALUES (?,?,?)",orderId,line.skuId(),line.quantity());
            store.event(before,store.stock(line.skuId(),true),orderId,"RESERVE","Order reservation",buyerId);
        }
        return store.reservation(orderId);
    }
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockReservedHold(long orderId, long buyerId) {
        var states = jdbc.queryForList(
                "SELECT state FROM inventory_reservation WHERE order_id=? AND buyer_id=? FOR UPDATE",
                String.class, orderId, buyerId);
        return !states.isEmpty() && "RESERVED".equals(states.getFirst());
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public Reservation release(long orderId,String inputReason) {
        if(orderId<=0)throw new Invalid();String reason=reason(inputReason);
        var reservation=store.reservation(orderId);
        if(reservation.state().equals("RELEASED"))return reservation;
        for(var line:reservation.lines()){
            if(!line.state().equals("RESERVED"))throw new Conflict("INVENTORY_STATE_CONFLICT");
            long skuId=Long.parseLong(line.skuId());var before=store.stock(skuId,true);
            if(before.version()==Long.MAX_VALUE)throw new Conflict("INVENTORY_VERSION_EXHAUSTED");
            int changed=jdbc.update("UPDATE inventory_stock SET reserved=reserved-?,version=version+1 WHERE sku_id=? AND reserved>=? AND version<?",line.quantity(),skuId,line.quantity(),Long.MAX_VALUE);
            if(changed!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");
            if(jdbc.update("UPDATE inventory_reservation_line SET state='RELEASED' WHERE order_id=? AND sku_id=? AND state='RESERVED'",orderId,skuId)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");
            store.event(before,store.stock(skuId,true),orderId,"RELEASE",reason,null);
        }
        if(jdbc.update("UPDATE inventory_reservation SET state='RELEASED' WHERE order_id=? AND state='RESERVED'",orderId)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");
        return store.reservation(orderId);
    }
 @Transactional(propagation=Propagation.MANDATORY)
 public void ship(long order,long actor){var r=store.reservation(order);if(r.state().equals("SHIPPED"))return;if(!r.state().equals("RESERVED"))throw new Conflict("INVENTORY_STATE_CONFLICT");for(var l:r.lines()){long sku=Long.parseLong(l.skuId());var before=store.stock(sku,true);if(jdbc.update("UPDATE inventory_stock SET physical=physical-?,reserved=reserved-?,version=version+1 WHERE sku_id=? AND physical>=? AND reserved>=? AND version<?",l.quantity(),l.quantity(),sku,l.quantity(),l.quantity(),Long.MAX_VALUE)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");if(jdbc.update("UPDATE inventory_reservation_line SET state='SHIPPED' WHERE order_id=? AND sku_id=? AND state='RESERVED'",order,sku)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");store.event(before,store.stock(sku,true),order,"SHIP","Simulated shipment",actor);}if(jdbc.update("UPDATE inventory_reservation SET state='SHIPPED' WHERE order_id=? AND state='RESERVED'",order)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");} @Transactional(propagation=Propagation.MANDATORY)
 public void returned(long order,long actor){var r=store.reservation(order);if(r.state().equals("RETURNED"))return;if(!r.state().equals("SHIPPED"))throw new Conflict("INVENTORY_STATE_CONFLICT");for(var l:r.lines()){long sku=Long.parseLong(l.skuId());var before=store.stock(sku,true);if(jdbc.update("UPDATE inventory_stock SET physical=physical+?,version=version+1 WHERE sku_id=? AND physical<=? AND version<?",l.quantity(),sku,Long.MAX_VALUE-l.quantity(),Long.MAX_VALUE)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");if(jdbc.update("UPDATE inventory_reservation_line SET state='RETURNED' WHERE order_id=? AND sku_id=? AND state='SHIPPED'",order,sku)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");store.event(before,store.stock(sku,true),order,"RETURN","Return physically inspected",actor);}if(jdbc.update("UPDATE inventory_reservation SET state='RETURNED' WHERE order_id=? AND state='SHIPPED'",order)!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");}}
