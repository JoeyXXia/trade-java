package dev.commerceflow.trade.flashsale;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.catalog.CatalogTypes;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.slf4j.MDC;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;

@Component
@Profile("database & flash-sale-orders")
public class FlashSaleOrderInbox {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final FlashSaleOrderFactory factory;
    private final TransactionTemplate tx;
    private static class Rejected extends RuntimeException {
        final String code;
        Rejected(String code) { this.code=code; }
    }
    public FlashSaleOrderInbox(JdbcTemplate jdbc,ObjectMapper json,FlashSaleOrderFactory factory,PlatformTransactionManager manager) {
        this.jdbc=jdbc; this.json=json; this.factory=factory; tx=new TransactionTemplate(manager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        jdbc.queryForList("SELECT event_id,payload_hash FROM flash_sale_order_inbox LIMIT 0");
    }

    public void accept(String key,byte[] body) throws Exception {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Consumer owns SQL commit");
        if(body==null || body.length==0 || body.length>60*1024 || key==null || !UUID.fromString(key).toString().equals(key))
            throw new IllegalArgumentException("Invalid order request envelope");
        var event=json.readTree(body);
        if(!event.isObject() || !event.path("schemaVersion").isInt() || event.path("schemaVersion").intValue()!=1
                || !key.equals(event.path("eventId").textValue()) || !"FLASH_SALE_ORDER_REQUESTED".equals(event.path("eventType").textValue()))
            throw new IllegalArgumentException("Invalid order request envelope");
        String text=new String(body,StandardCharsets.UTF_8), hash=FlashSaleOrders.hash(body);
        String previous=MDC.get("traceId");
        try {
            String trace=event.path("traceId").textValue();
            if(trace==null || trace.isBlank() || trace.length()>128) throw new IllegalArgumentException("Invalid event trace");
            MDC.put("traceId",dev.commerceflow.trade.identity.TraceIds.safe(trace));
            try { tx.executeWithoutResult(status -> apply(key,text,hash,null)); }
            catch(Rejected failure) { tx.executeWithoutResult(status -> apply(key,text,hash,failure.code)); }
            catch(CatalogTypes.Missing failure) { tx.executeWithoutResult(status -> apply(key,text,hash,"PRODUCT_UNAVAILABLE")); }
            catch(CatalogTypes.Conflict failure) {
                if(!"CATALOG_NOT_SELLABLE".equals(failure.code)) throw failure;
                tx.executeWithoutResult(status -> apply(key,text,hash,"CATALOG_NOT_SELLABLE"));
            }
            org.slf4j.LoggerFactory.getLogger(getClass()).info("phase=flash_sale_consume outcome=COMMITTED");
        } finally { if(previous==null) MDC.remove("traceId"); else MDC.put("traceId",previous); }
    }

    private void apply(String key,String payload,String hash,String rejection) {
        var events=jdbc.queryForList("SELECT attempt_id,epoch,payload FROM flash_sale_order_outbox WHERE event_id=?",key);
        if(events.isEmpty() || !payload.equals(events.getFirst().get("payload"))) throw new IllegalArgumentException("Unregistered or changed event");
        var event=events.getFirst(); String id=(String)event.get("attempt_id");
        var identity=jdbc.queryForMap("SELECT buyer_id,activity_id FROM purchase_attempt WHERE id=?",id);
        long buyer=((Number)identity.get("buyer_id")).longValue();
        var user=jdbc.queryForMap("SELECT enabled,role FROM app_user WHERE id=? FOR UPDATE",buyer);
        var activity=jdbc.queryForMap("SELECT epoch,sku_id FROM flash_sale_activity WHERE id=? FOR UPDATE",identity.get("activity_id"));
        var attempt=jdbc.queryForMap("SELECT * FROM purchase_attempt WHERE id=? FOR UPDATE",id);
        var prior=jdbc.queryForList("SELECT payload_hash FROM flash_sale_order_inbox WHERE event_id=?",String.class,key);
        if(!prior.isEmpty()) {
            if(!hash.equals(prior.getFirst())) throw new IllegalArgumentException("Changed duplicate");
            return;
        }
        if(Set.of("RELEASING","RELEASED").contains(attempt.get("state"))) {
            jdbc.update("INSERT INTO flash_sale_order_inbox(event_id,attempt_id,payload_hash) VALUES (?,?,?)",key,id,hash);
            return; // A late delivery cannot resurrect an SQL-sealed intent.
        }
        if(!"QUEUED".equals(attempt.get("state"))) throw new IllegalStateException("Attempt not queued");
        // Pause is a retryable handoff stop, never a business rejection or an acknowledged lost order.
        FlashSaleRebuildStore.requireOpen(jdbc,((Number)identity.get("activity_id")).longValue());
        if(rejection!=null) {
            jdbc.update("UPDATE purchase_attempt SET state='REJECTED',failure_code=? WHERE id=?",rejection,id);
        } else {
            if(!Boolean.TRUE.equals(user.get("enabled")) || !"BUYER".equals(user.get("role"))) throw new Rejected("BUYER_UNAVAILABLE");
            if(!Objects.equals(event.get("epoch"),activity.get("epoch")) || !Objects.equals(event.get("epoch"),attempt.get("epoch")))
                throw new Rejected("FLASH_SALE_EPOCH_CHANGED");
            if(jdbc.update("UPDATE flash_sale_activity SET allocated_quantity=allocated_quantity+1 WHERE id=? AND allocated_quantity<total_quantity",
                    identity.get("activity_id"))!=1) throw new Rejected("FLASH_SALE_QUOTA_EXHAUSTED");
            long order=factory.create(attempt,((Number)activity.get("sku_id")).longValue());
            jdbc.update("UPDATE purchase_attempt SET state='ORDER_SUBMITTED',order_id=?,allocation_held=TRUE WHERE id=?",order,id);
        }
        jdbc.update("INSERT INTO flash_sale_order_inbox(event_id,attempt_id,payload_hash) VALUES (?,?,?)",key,id,hash);
    }
}
