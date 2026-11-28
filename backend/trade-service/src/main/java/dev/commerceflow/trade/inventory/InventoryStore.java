package dev.commerceflow.trade.inventory;

import java.util.*;
import dev.commerceflow.trade.identity.TraceIds;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import static dev.commerceflow.trade.inventory.InventoryTypes.*;

@Repository @Profile("database")
public class InventoryStore {
    private final JdbcTemplate jdbc;
    public InventoryStore(JdbcTemplate jdbc) {
        this.jdbc=jdbc;
        jdbc.queryForList("SELECT sku_id,physical,reserved,version FROM inventory_stock LIMIT 0");
        jdbc.queryForList("SELECT order_id,buyer_id,request_hash,creation_token,state FROM inventory_reservation LIMIT 0");
        jdbc.queryForList("SELECT order_id,sku_id,quantity,state FROM inventory_reservation_line LIMIT 0");
        jdbc.queryForList("SELECT id,sku_id,stock_version,reason FROM inventory_event LIMIT 0");
    }
    record Stock(long skuId,long physical,long reserved,long version) {
        StockView view(){return new StockView(Long.toString(skuId),Long.toString(physical),Long.toString(reserved),Long.toString(physical-reserved),Long.toString(version));}
    }
    Stock stock(long skuId,boolean lock) {
        return jdbc.query("SELECT sku_id,physical,reserved,version FROM inventory_stock WHERE sku_id=?"+(lock?" FOR UPDATE":""),
            (r,n)->new Stock(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4)),skuId).stream().findFirst().orElseThrow(Missing::new);
    }
    void event(Stock before,Stock after,Long orderId,String kind,String reason,Long actor) {
        try {
            jdbc.update("INSERT INTO inventory_event(id,sku_id,order_id,kind,stock_version,before_physical,before_reserved,after_physical,after_reserved,reason,actor_user_id,trace_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),after.skuId(),orderId,kind,after.version(),before.physical(),before.reserved(),after.physical(),after.reserved(),reason,actor,TraceIds.current());
        } catch(DuplicateKeyException e){throw new Conflict("INVENTORY_AUDIT_CONFLICT");}
    }
    Reservation reservation(long orderId) {
        var states=jdbc.queryForList("SELECT state FROM inventory_reservation WHERE order_id=? FOR UPDATE",String.class,orderId);
        if(states.isEmpty())throw new Missing();
        var lines=jdbc.query("SELECT sku_id,quantity,state FROM inventory_reservation_line WHERE order_id=? ORDER BY sku_id FOR UPDATE",
            (r,n)->new HeldLine(Long.toString(r.getLong(1)),r.getInt(2),r.getString(3)),orderId);
        return new Reservation(Long.toString(orderId),states.getFirst(),List.copyOf(lines));
    }
    List<Event> history(long skuId,int limit) {
        if(limit<1 || limit>100)throw new Invalid();
        stock(skuId,false);
        return jdbc.query("SELECT id,sku_id,order_id,kind,stock_version,before_physical,before_reserved,after_physical,after_reserved,reason,actor_user_id,trace_id,created_at FROM inventory_event WHERE sku_id=? ORDER BY stock_version DESC LIMIT ?",
            (r,n)->new Event(r.getString(1),Long.toString(r.getLong(2)),r.getObject(3)==null?null:Long.toString(r.getLong(3)),r.getString(4),Long.toString(r.getLong(5)),
                Long.toString(r.getLong(6)),Long.toString(r.getLong(7)),Long.toString(r.getLong(8)),Long.toString(r.getLong(9)),r.getString(10),
                r.getObject(11)==null?null:Long.toString(r.getLong(11)),r.getString(12),r.getTimestamp(13).toInstant().toString()),skuId,limit);
    }
}
