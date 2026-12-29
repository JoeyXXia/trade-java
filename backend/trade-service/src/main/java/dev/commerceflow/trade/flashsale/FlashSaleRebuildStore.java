package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.catalog.CatalogTypes.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** Short SQL checkpoints only. Redis is never called while these locks are held. */
@Service
@Profile("database & flash-sale-admission & flash-sale-orders & flash-sale-recovery")
public class FlashSaleRebuildStore {
    private final JdbcTemplate jdbc;
    public record Plan(long activity,String previous,String epoch,int remaining,String phase,boolean first) {}
    public FlashSaleRebuildStore(JdbcTemplate jdbc) {
        this.jdbc=jdbc;
        jdbc.queryForList("SELECT admission_phase,rebuild_epoch FROM flash_sale_activity LIMIT 0");
        jdbc.queryForList("SELECT retired_by_epoch FROM purchase_attempt LIMIT 0");
    }
    private Map<String,Object> activity(long id) {
        return jdbc.queryForList("SELECT * FROM flash_sale_activity WHERE id=? FOR UPDATE",id)
                .stream().findFirst().orElseThrow(Missing::new);
    }
    static void requireOpen(JdbcTemplate jdbc,long id) {
        if(!"OPEN".equals(jdbc.queryForObject("SELECT admission_phase FROM flash_sale_activity WHERE id=?",String.class,id)))
            throw new Conflict("FLASH_SALE_PAUSED");
    }
    @Transactional
    public void pause(long id) {
        var row=activity(id);
        if("OPEN".equals(row.get("admission_phase")))
            jdbc.update("UPDATE flash_sale_activity SET admission_phase='PAUSED' WHERE id=?",id);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Plan prepare(long id,long actor) {
        var sale=activity(id); String phase=(String)sale.get("admission_phase");
        if("OPEN".equals(phase)) {
            if(sale.get("rebuild_epoch")!=null) return plan(id,sale,false);
            throw new Conflict("FLASH_SALE_PAUSE_REQUIRED");
        }
        if(!"PAUSED".equals(phase)) return plan(id,sale,false);
        var attempts=jdbc.queryForList("SELECT * FROM purchase_attempt WHERE activity_id=? ORDER BY id FOR UPDATE",id);
        int held=0,retained=0,retired=0;
        for(var attempt:attempts) {
            if(Boolean.TRUE.equals(attempt.get("allocation_held"))) held++;
            if(!Boolean.TRUE.equals(attempt.get("qualification_held"))) continue;
            Object order=attempt.get("order_id");
            if(order!=null) {
                String state=jdbc.queryForObject("SELECT state FROM trade_order WHERE id=? FOR UPDATE",String.class,order);
                // A recorded payment stays consumed even after a later refund/return.
                if(jdbc.queryForObject("SELECT COUNT(*) FROM trade_payment WHERE order_id=?",Integer.class,order)>0) {
                    if(!Boolean.TRUE.equals(attempt.get("allocation_held"))) throw new Conflict("FLASH_SALE_ALLOCATION_MISMATCH");
                    retained++; continue;
                }
                if(!"CLOSED".equals(state) || !releasedInventory(order)) throw new Conflict("FLASH_SALE_UNSETTLED_ATTEMPTS");
            }
            retired++;
        }
        if(held!=((Number)sale.get("allocated_quantity")).intValue()) throw new Conflict("FLASH_SALE_ALLOCATION_MISMATCH");
        int remaining=((Number)sale.get("total_quantity")).intValue()-retained;
        String next=UUID.randomUUID().toString();
        // Pause + activity lock excludes new checkpoints and consumers. Seal before Redis fencing.
        jdbc.update("""
                UPDATE purchase_attempt p SET state='RELEASING',failure_code=COALESCE(failure_code,'EPOCH_REBUILD'),
                    recovery_token=NULL,recovery_until=NULL,recovery_next_at=NULL
                WHERE activity_id=? AND qualification_held=TRUE
                  AND NOT EXISTS(SELECT 1 FROM trade_payment t WHERE t.order_id=p.order_id)
                """,id);
        jdbc.update("""
                UPDATE flash_sale_activity SET admission_phase='INSTALLING',rebuild_epoch=?,rebuild_previous_epoch=epoch,
                    rebuild_remaining=?,rebuild_started_at=NOW(6),rebuild_completed_at=NULL,
                    redis_initialization_started=TRUE WHERE id=?
                """,next,remaining,id);
        jdbc.update("""
                INSERT INTO flash_sale_rebuild_audit(epoch,activity_id,previous_epoch,actor_id,remaining_quantity,retained_quantity,retired_attempts)
                VALUES (?,?,?,?,?,?,?)
                """,next,id,sale.get("epoch"),actor,remaining,retained,retired);
        return new Plan(id,(String)sale.get("epoch"),next,remaining,"INSTALLING",true);
    }
    private boolean releasedInventory(Object order) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM inventory_saga_outbox WHERE order_id=? AND purpose IN ('CANCEL','CLOSE')
                 AND status='APPLIED' AND result_event_id IS NOT NULL
                 AND JSON_UNQUOTE(JSON_EXTRACT(result,'$.eventType'))='INVENTORY_RELEASED'
                """,Integer.class,order)>0;
    }
    private Plan plan(long id,Map<String,Object> row,boolean first) {
        return new Plan(id,(String)row.get("rebuild_previous_epoch"),(String)row.get("rebuild_epoch"),
                ((Number)row.get("rebuild_remaining")).intValue(),(String)row.get("admission_phase"),first);
    }
    @Transactional
    public void installed(Plan plan) {
        var row=activity(plan.activity());
        if(!Objects.equals(row.get("rebuild_epoch"),plan.epoch())) throw new Conflict("FLASH_SALE_REBUILD_CHANGED");
        if(!"INSTALLING".equals(row.get("admission_phase"))) return;
        jdbc.update("""
                UPDATE purchase_attempt SET state='RELEASED',qualification_held=FALSE,allocation_held=FALSE,
                    release_decision='EPOCH_RETIRED',retired_by_epoch=?,released_at=NOW(6),
                    recovery_next_at=NULL,recovery_token=NULL,recovery_until=NULL,recovery_error=NULL
                WHERE activity_id=? AND qualification_held=TRUE AND state='RELEASING'
                """,plan.epoch(),plan.activity());
        // Paid attempts retain their historical epoch/qualification, but have no recovery work left.
        // Invalidate any pre-pause owner so it cannot requeue an obsolete epoch after this commit.
        jdbc.update("""
                UPDATE purchase_attempt p SET recovery_next_at=NULL,recovery_token=NULL,recovery_until=NULL,recovery_error=NULL
                WHERE activity_id=? AND qualification_held=TRUE
                  AND EXISTS(SELECT 1 FROM trade_payment t WHERE t.order_id=p.order_id)
                """,plan.activity());
        jdbc.update("""
                UPDATE flash_sale_activity SET epoch=?,allocated_quantity=total_quantity-rebuild_remaining,
                    admission_phase='INSTALLED' WHERE id=?
                """,plan.epoch(),plan.activity());
        jdbc.update("UPDATE flash_sale_rebuild_audit SET installed_at=NOW(6) WHERE epoch=?",plan.epoch());
    }
    @Transactional
    public void resume(Plan plan) {
        var row=activity(plan.activity());
        if(!Objects.equals(row.get("epoch"),plan.epoch()) || !Objects.equals(row.get("rebuild_epoch"),plan.epoch()))
            throw new Conflict("FLASH_SALE_REBUILD_CHANGED");
        if("OPEN".equals(row.get("admission_phase"))) return;
        if(!"INSTALLED".equals(row.get("admission_phase"))) throw new Conflict("FLASH_SALE_REBUILD_NOT_INSTALLED");
        jdbc.update("UPDATE flash_sale_activity SET admission_phase='OPEN',rebuild_completed_at=NOW(6) WHERE id=?",plan.activity());
        jdbc.update("UPDATE flash_sale_rebuild_audit SET completed_at=NOW(6) WHERE epoch=?",plan.epoch());
    }
}
