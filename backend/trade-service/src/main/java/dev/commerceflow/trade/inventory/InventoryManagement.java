package dev.commerceflow.trade.inventory;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static dev.commerceflow.trade.inventory.InventoryTypes.*;

@Service @Profile("database") @PreAuthorize("hasRole('ADMIN')")
public class InventoryManagement {
    private final JdbcTemplate jdbc;
    private final InventoryStore store;
    private final InventoryReservationSaga saga;
    public InventoryManagement(JdbcTemplate jdbc, InventoryStore store, InventoryReservationSaga saga) {
        this.jdbc = jdbc;
        this.store = store;
        this.saga = saga;
    }
    private long actor(){return Long.parseLong(((JwtAuthenticationToken)SecurityContextHolder.getContext().getAuthentication()).getToken().getSubject());}
    @Transactional(readOnly=true) public StockView get(long skuId){return store.stock(skuId,false).view();}
    @Transactional(readOnly=true) public List<Event> history(long skuId,int limit){return store.history(skuId,limit);}
    @Transactional public StockView initialize(long skuId,Initialize input) {
        requireLocalWrites();
        long physical=unsigned(input.physical());String reason=reason(input.reason());
        if(jdbc.queryForList("SELECT id FROM catalog_sku WHERE id=?",Long.class,skuId).isEmpty())throw new Missing();
        try{jdbc.update("INSERT INTO inventory_stock(sku_id,physical) VALUES (?,?)",skuId,physical);}
        catch(DuplicateKeyException e){throw new Conflict("INVENTORY_ALREADY_INITIALIZED");}
        var after=store.stock(skuId,true);
        store.event(new InventoryStore.Stock(skuId,0,0,0),after,null,"INITIALIZE",reason,actor());
        return after.view();
    }
    @Transactional public StockView adjust(long skuId,Adjust input) {
        requireLocalWrites();
        long physical=unsigned(input.physical()),expected=unsigned(input.version());String reason=reason(input.reason());
        var before=store.stock(skuId,true);
        if(before.version()!=expected)throw new Conflict("INVENTORY_STALE_VERSION");
        if(physical<before.reserved())throw new Conflict("INVENTORY_BELOW_RESERVED");
        if(before.version()==Long.MAX_VALUE)throw new Conflict("INVENTORY_VERSION_EXHAUSTED");
        int changed=jdbc.update("UPDATE inventory_stock SET physical=?,version=version+1 WHERE sku_id=? AND version=? AND reserved<=? AND version<?",physical,skuId,expected,physical,Long.MAX_VALUE);
        if(changed!=1)throw new Conflict("INVENTORY_STATE_CONFLICT");
        var after=store.stock(skuId,true);store.event(before,after,null,"ADJUST",reason,actor());return after.view();
    }

    private void requireLocalWrites() {
        if (saga.enabled()) {
            throw new Conflict("LOCAL_INVENTORY_WRITES_DISABLED");
        }
    }
}
