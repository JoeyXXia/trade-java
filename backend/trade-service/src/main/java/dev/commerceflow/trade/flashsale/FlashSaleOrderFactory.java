package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.catalog.CatalogAvailability;
import dev.commerceflow.trade.inventory.InventoryReservationSaga;
import dev.commerceflow.trade.inventory.OrderInventory;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;

/** Trusted coordinator only. Buyer, SKU and price come from the locked durable intent. */
@Component
@Profile("database & flash-sale-orders")
public class FlashSaleOrderFactory {
    private final JdbcTemplate jdbc;
    private final CatalogAvailability catalog;
    private final InventoryReservationSaga saga;

    public FlashSaleOrderFactory(JdbcTemplate jdbc, CatalogAvailability catalog, InventoryReservationSaga saga) {
        this.jdbc=jdbc; this.catalog=catalog; this.saga=saga;
        if (!saga.enabled()) throw new IllegalStateException("Flash-sale orders require confirmed remote inventory mode");
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public long create(Map<String,Object> attempt, long sku) {
        long buyer=((Number)attempt.get("buyer_id")).longValue();
        var quote=catalog.requireSellable(sku,1);
        long price=((Number)attempt.get("sale_price_cents")).longValue();
        long payable=Math.addExact(price,1000L);
        var key=new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement=connection.prepareStatement("INSERT INTO trade_order(buyer_id,state,receiver,address) VALUES (?,'RESERVING',?,?)",
                    java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1,buyer); statement.setString(2,(String)attempt.get("receiver"));
            statement.setString(3,(String)attempt.get("address")); return statement;
        },key);
        long order=Objects.requireNonNull(key.getKey()).longValue();
        jdbc.update("""
                INSERT INTO price_snapshot(order_id,buyer_id,request_hash,subtotal_cents,discount_cents,shipping_cents,payable_cents)
                VALUES (?,?,?,?,0,1000,?)
                """,order,buyer,FlashSaleOrders.hash(((String)attempt.get("id")).getBytes(java.nio.charset.StandardCharsets.UTF_8)),price,payable);
        jdbc.update("""
                INSERT INTO price_snapshot_line(order_id,sku_id,sku_name,unit_price_cents,quantity,product_version)
                VALUES (?,?,?,?,1,?)
                """,order,sku,quote.name(),price,quote.productVersion());
        saga.enqueueReserve(order,buyer,List.of(new OrderInventory.Line(sku,1)));
        return order;
    }
}
