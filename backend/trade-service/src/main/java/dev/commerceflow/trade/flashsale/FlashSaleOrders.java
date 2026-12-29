package dev.commerceflow.trade.flashsale;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.catalog.CatalogTypes.*;
import dev.commerceflow.trade.identity.TraceIds;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Profile("database & flash-sale-orders")
public class FlashSaleOrders {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public FlashSaleOrders(JdbcTemplate jdbc,ObjectMapper json) {
        this.jdbc=jdbc; this.json=json;
        jdbc.queryForList("SELECT receiver,order_id,failure_code,allocation_held FROM purchase_attempt LIMIT 0");
        jdbc.queryForList("SELECT event_id,lease_token FROM flash_sale_order_outbox LIMIT 0");
    }
    public record Shipping(String receiver,String address) {}
    public record Result(String attemptId,String state,String orderId,String orderState,String failureCode,String resultUrl) {}

    public static Shipping canonical(Shipping input) {
        if(input==null || input.receiver()==null || input.address()==null || input.receiver().isBlank()
                || input.address().isBlank() || input.receiver().length()>64 || input.address().length()>500) throw new Invalid();
        return new Shipping(input.receiver().strip(),input.address().strip());
    }

    @Transactional
    @PreAuthorize("hasRole('BUYER')")
    public Result queue(UUID id,String epoch,Shipping shipping) {
        var normalized=canonical(shipping); long buyer=FlashSaleService.actor();
        jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND role='BUYER' FOR UPDATE",Long.class,buyer)
                .stream().findFirst().orElseThrow(Missing::new);
        Long activity=jdbc.queryForList("SELECT activity_id FROM purchase_attempt WHERE id=? AND buyer_id=?",Long.class,id.toString(),buyer)
                .stream().findFirst().orElseThrow(Missing::new);
        String current=jdbc.queryForObject("SELECT epoch FROM flash_sale_activity WHERE id=? FOR SHARE",String.class,activity);
        FlashSaleRebuildStore.requireOpen(jdbc,activity);
        var row=jdbc.queryForMap("SELECT * FROM purchase_attempt WHERE id=? AND buyer_id=? FOR UPDATE",id.toString(),buyer);
        if(!Objects.equals(epoch,current) || !Objects.equals(epoch,row.get("epoch"))) throw new Conflict("FLASH_SALE_EPOCH_CHANGED");
        if(!"PENDING_ADMISSION".equals(row.get("state")) && !"PREPARED".equals(row.get("state"))) {
            if(!normalized.receiver().equals(row.get("receiver")) || !normalized.address().equals(row.get("address")))
                throw new Conflict("FLASH_SALE_SHIPPING_CONFLICT");
            return result(id,buyer);
        }
        if("PREPARED".equals(row.get("state")) && (!normalized.receiver().equals(row.get("receiver"))
                || !normalized.address().equals(row.get("address")))) throw new Conflict("FLASH_SALE_SHIPPING_CONFLICT");
        enqueue(id.toString(),epoch,normalized);
        return result(id,buyer);
    }

    // Caller owns the buyer/activity/attempt locks and verified an ADMITTED Redis result.
    void enqueue(String id,String epoch,Shipping normalized) {
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Order handoff requires its SQL transaction");
        long activity=jdbc.queryForObject("SELECT activity_id FROM purchase_attempt WHERE id=?",Long.class,id);
        FlashSaleRebuildStore.requireOpen(jdbc,activity);
        String event=UUID.randomUUID().toString();
        String payload;
        try { payload=json.writeValueAsString(Map.of("eventId",event,"schemaVersion",1,"eventType","FLASH_SALE_ORDER_REQUESTED",
                "attemptId",id,"epoch",epoch,"traceId",TraceIds.current(),"occurredAt",Instant.now().toString())); }
        catch(com.fasterxml.jackson.core.JsonProcessingException failure) { throw new IllegalStateException(failure); }
        jdbc.update("UPDATE purchase_attempt SET state='QUEUED',receiver=?,address=? WHERE id=?",normalized.receiver(),normalized.address(),id);
        jdbc.update("INSERT INTO flash_sale_order_outbox(event_id,attempt_id,epoch,payload) VALUES (?,?,?,?)",event,id,epoch,payload);
    }

    @Transactional(readOnly=true)
    @PreAuthorize("hasRole('BUYER')")
    public Result get(UUID id) { return result(id,FlashSaleService.actor()); }

    private Result result(UUID id,long buyer) {
        var rows=jdbc.queryForList("""
                SELECT p.state,p.order_id,p.failure_code,o.state order_state FROM purchase_attempt p
                LEFT JOIN trade_order o ON o.id=p.order_id WHERE p.id=? AND p.buyer_id=?
                """,id.toString(),buyer);
        if(rows.isEmpty()) throw new Missing();
        var row=rows.getFirst(); String state=(String)row.get("state"), orderState=(String)row.get("order_state");
        if("ORDER_SUBMITTED".equals(state)) state=switch(orderState) {
            case "RESERVING","RESERVATION_CANCELING","CLOSING" -> "WAITING_INVENTORY";
            case "RESERVATION_FAILED","CLOSED" -> "ORDER_FAILED";
            default -> "ORDER_CREATED";
        };
        return new Result(id.toString(),state,Objects.toString(row.get("order_id"),null),orderState,
                (String)row.get("failure_code"),"/flash-sale-attempts/"+id+"/result");
    }

    static String hash(byte[] body) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
