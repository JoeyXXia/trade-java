package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.catalog.CatalogTypes.*;
import dev.commerceflow.trade.inventory.InventoryReservationSaga;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Profile("database & flash-sale-orders & flash-sale-recovery")
public class FlashSaleRecoveryStore {
    private final JdbcTemplate jdbc;
    private final FlashSaleOrders orders;
    private final InventoryReservationSaga saga;
    public record Claim(String id,long buyer,long activity,String epoch,String token,int attempt) {}
    public record Snapshot(String state,boolean expired,boolean shipping,Long order) {}
    public enum Action { WAIT, CLOSE_PAYMENT, RELEASE, DONE }

    public FlashSaleRecoveryStore(JdbcTemplate jdbc,FlashSaleOrders orders,InventoryReservationSaga saga) {
        this.jdbc=jdbc; this.orders=orders; this.saga=saga;
        jdbc.queryForList("SELECT allocation_held,recovery_next_at,recovery_token,release_decision FROM purchase_attempt LIMIT 0");
    }

    @Transactional
    @PreAuthorize("hasRole('BUYER')")
    public void prepare(UUID id,FlashSaleOrders.Shipping input) {
        var shipping=FlashSaleOrders.canonical(input); long buyer=FlashSaleService.actor();
        if(jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND role='BUYER' FOR UPDATE",Long.class,buyer).isEmpty()) throw new Missing();
        var identities=jdbc.queryForList("SELECT activity_id FROM purchase_attempt WHERE id=? AND buyer_id=?",Long.class,id.toString(),buyer);
        if(identities.isEmpty()) throw new Missing();
        String epoch=jdbc.queryForObject("SELECT epoch FROM flash_sale_activity WHERE id=? FOR SHARE",String.class,identities.getFirst());
        FlashSaleRebuildStore.requireOpen(jdbc,identities.getFirst());
        var row=jdbc.queryForMap("SELECT state,epoch,receiver,address FROM purchase_attempt WHERE id=? FOR UPDATE",id.toString());
        if(!Objects.equals(epoch,row.get("epoch"))) throw new Conflict("FLASH_SALE_EPOCH_CHANGED");
        if(row.get("receiver")!=null && (!shipping.receiver().equals(row.get("receiver")) || !shipping.address().equals(row.get("address"))))
            throw new Conflict("FLASH_SALE_SHIPPING_CONFLICT");
        if("PENDING_ADMISSION".equals(row.get("state"))) jdbc.update("""
                UPDATE purchase_attempt SET state='PREPARED',receiver=?,address=?,recovery_next_at=NOW(6) WHERE id=?
                """,shipping.receiver(),shipping.address(),id.toString());
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Claim claim(UUID requested) {
        var rows=jdbc.queryForList("""
                SELECT id,buyer_id,activity_id,epoch,recovery_attempts FROM purchase_attempt
                WHERE qualification_held=TRUE AND recovery_next_at<=NOW(6)
                  AND (recovery_until IS NULL OR recovery_until<=NOW(6))
                """+(requested==null?"":" AND id=?")+" ORDER BY recovery_next_at,id LIMIT 1 FOR UPDATE SKIP LOCKED",
                requested==null?new Object[0]:new Object[]{requested.toString()});
        if(rows.isEmpty()) return null;
        var row=rows.getFirst(); String token=UUID.randomUUID().toString();
        int attempt=(int)Math.min(Integer.MAX_VALUE,((Number)row.get("recovery_attempts")).longValue()+1);
        jdbc.update("UPDATE purchase_attempt SET recovery_token=?,recovery_until=TIMESTAMPADD(SECOND,30,NOW(6)),recovery_attempts=? WHERE id=?",
                token,attempt,row.get("id"));
        return new Claim((String)row.get("id"),((Number)row.get("buyer_id")).longValue(),
                ((Number)row.get("activity_id")).longValue(),(String)row.get("epoch"),token,attempt);
    }

    @Transactional(readOnly=true)
    public Snapshot snapshot(Claim claim) {
        return jdbc.query("""
                SELECT state,created_at<=TIMESTAMPADD(MINUTE,-15,NOW(6)),receiver IS NOT NULL,order_id
                FROM purchase_attempt WHERE id=? AND recovery_token=? AND recovery_until>NOW(6)
                """,(r,n)->new Snapshot(r.getString(1),r.getBoolean(2),r.getBoolean(3),(Long)r.getObject(4)),claim.id(),claim.token())
                .stream().findFirst().orElse(null);
    }

    private Map<String,Object> lock(Claim claim) {
        jdbc.queryForList("SELECT id FROM app_user WHERE id=? FOR UPDATE",Long.class,claim.buyer());
        String epoch=jdbc.queryForObject("SELECT epoch FROM flash_sale_activity WHERE id=? FOR UPDATE",String.class,claim.activity());
        String phase=jdbc.queryForObject("SELECT admission_phase FROM flash_sale_activity WHERE id=?",String.class,claim.activity());
        if(Set.of("INSTALLING","INSTALLED").contains(phase)) return null;
        var rows=jdbc.queryForList("SELECT * FROM purchase_attempt WHERE id=? AND recovery_token=? AND recovery_until>NOW(6) FOR UPDATE",claim.id(),claim.token());
        if(rows.isEmpty()) return null;
        var row=rows.getFirst();
        if(!claim.epoch().equals(epoch) || !claim.epoch().equals(row.get("epoch"))) throw new Conflict("FLASH_SALE_EPOCH_CHANGED");
        if(row.get("order_id")!=null) jdbc.queryForList("SELECT id FROM trade_order WHERE id=? FOR UPDATE",Long.class,row.get("order_id"));
        return row;
    }

    @Transactional
    public boolean checkpoint(Claim claim) {
        var row=lock(claim);
        if(row==null || !"PREPARED".equals(row.get("state"))) return false;
        orders.enqueue(claim.id(),claim.epoch(),new FlashSaleOrders.Shipping((String)row.get("receiver"),(String)row.get("address")));
        defer(claim,"WAITING_ORDER",30); return true;
    }

    @Transactional
    public Action orderAction(Claim claim) {
        var row=lock(claim); if(row==null || !"ORDER_SUBMITTED".equals(row.get("state"))) return Action.WAIT;
        long order=((Number)row.get("order_id")).longValue();
        var state=jdbc.queryForMap("SELECT state,created_at<=TIMESTAMPADD(MINUTE,-15,NOW(6)) expired FROM trade_order WHERE id=?",order);
        String value=(String)state.get("state");
        if("PAID".equals(value)) {
            jdbc.update("UPDATE purchase_attempt SET recovery_next_at=NULL,recovery_token=NULL,recovery_until=NULL,recovery_error=NULL WHERE id=?",claim.id());
            return Action.DONE;
        }
        if("CLOSED".equals(value)) return releasedInventory(order)?Action.RELEASE:Action.WAIT;
        if("CLOSING".equals(value)) return Action.CLOSE_PAYMENT;
        boolean expired=((Number)state.get("expired")).intValue()==1;
        if("RESERVATION_FAILED".equals(value)) {
            if(jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment_attempt WHERE order_id=?",Integer.class,order)!=0) return Action.WAIT;
            jdbc.update("UPDATE trade_order SET state='RESERVATION_CANCELING' WHERE id=?",order);
            saga.enqueueEffect(order,claim.buyer(),InventoryReservationSaga.Purpose.CANCEL,
                    Map.of("reason","FLASH_SALE_RESERVATION_FAILED"),Map.of(),null);
        } else if("RESERVING".equals(value) && expired) saga.cancelBeforePayment(order,claim.buyer());
        else if("PENDING_PAYMENT".equals(value) && expired) return Action.CLOSE_PAYMENT;
        return Action.WAIT;
    }

    private boolean releasedInventory(long order) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment WHERE order_id=?",Integer.class,order)==0
                && jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_saga_outbox WHERE order_id=? AND purpose IN ('CANCEL','CLOSE')
                AND status='APPLIED' AND result_event_id IS NOT NULL
                AND JSON_UNQUOTE(JSON_EXTRACT(result,'$.eventType'))='INVENTORY_RELEASED'
                """,Integer.class,order)>0;
    }

    @Transactional
    public boolean seal(Claim claim,String reason) {
        var row=lock(claim); if(row==null) return false;
        String state=(String)row.get("state");
        if("RELEASING".equals(state)) return true;
        if("ORDER_SUBMITTED".equals(state)) {
            long order=((Number)row.get("order_id")).longValue();
            if(!"CLOSED".equals(jdbc.queryForObject("SELECT state FROM trade_order WHERE id=?",String.class,order)) || !releasedInventory(order)) return false;
        } else if(!Set.of("PENDING_ADMISSION","PREPARED","QUEUED","REJECTED").contains(state)) return false;
        jdbc.update("UPDATE purchase_attempt SET state='RELEASING',failure_code=COALESCE(failure_code,?) WHERE id=?",reason,claim.id());
        return true;
    }

    @Transactional
    public boolean finish(Claim claim,String decision) {
        if(!Set.of("RETURNED","CANCELED").contains(decision)) throw new IllegalArgumentException("Unconfirmed Redis release");
        var row=lock(claim); if(row==null || !"RELEASING".equals(row.get("state"))) return false;
        if(Boolean.TRUE.equals(row.get("allocation_held")) && jdbc.update("""
                UPDATE flash_sale_activity SET allocated_quantity=allocated_quantity-1
                WHERE id=? AND epoch=? AND allocated_quantity>0
                """,claim.activity(),claim.epoch())!=1) throw new IllegalStateException("SQL allocation does not reconcile");
        jdbc.update("""
                UPDATE purchase_attempt SET state='RELEASED',qualification_held=FALSE,allocation_held=FALSE,
                release_decision=?,released_at=NOW(6),recovery_next_at=NULL,recovery_token=NULL,recovery_until=NULL,recovery_error=NULL WHERE id=?
                """,decision,claim.id());
        return true;
    }

    @Transactional
    public void defer(Claim claim,String error,int seconds) {
        jdbc.update("""
                UPDATE purchase_attempt SET recovery_next_at=TIMESTAMPADD(SECOND,?,NOW(6)),recovery_error=?,recovery_token=NULL,recovery_until=NULL
                WHERE id=? AND recovery_token=? AND recovery_until>NOW(6)
                """,seconds,error.substring(0,Math.min(64,error.length())),claim.id(),claim.token());
    }
}
