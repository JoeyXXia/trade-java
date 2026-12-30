package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.catalog.CatalogAvailability;
import dev.commerceflow.trade.catalog.CatalogTypes.Conflict;
import dev.commerceflow.trade.catalog.CatalogTypes.Invalid;
import dev.commerceflow.trade.catalog.CatalogTypes.Missing;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static dev.commerceflow.trade.catalog.CatalogTypes.number;
import static dev.commerceflow.trade.flashsale.FlashSaleTypes.*;

@Service
@Profile("database")
public class FlashSaleService {
    private final JdbcTemplate jdbc;
    private final CatalogAvailability catalog;
    private final FlashSaleLoadPolicy loadPolicy;

    public FlashSaleService(JdbcTemplate jdbc, CatalogAvailability catalog,FlashSaleLoadPolicy policy) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.loadPolicy=policy;
        jdbc.queryForList("SELECT id,epoch FROM flash_sale_activity LIMIT 0");
        jdbc.queryForList("SELECT admission_phase FROM flash_sale_activity LIMIT 0");
        jdbc.queryForList("SELECT id,active_buyer_id FROM purchase_attempt LIMIT 0");
    }

    @Transactional
    @PreAuthorize("hasRole('ADMIN')")
    public Activity create(Create input) {
        long sku = number(input.skuId(), true);
        long price = number(input.salePriceCents(), true);
        Instant starts = time(input.startsAt());
        Instant ends = time(input.endsAt());
        if (!starts.isBefore(ends) || input.totalQuantity() == null || input.totalQuantity() < 1
                || input.title() == null || input.title().isBlank() || input.title().strip().length() > 128) {
            throw new Invalid();
        }
        try {
            Math.addExact(price, 1000L);
        } catch (ArithmeticException overflow) {
            throw new Invalid();
        }
        catalog.requireSellable(sku, 1);
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO flash_sale_activity(title,sku_id,sale_price_cents,total_quantity,starts_at,ends_at,epoch,created_by)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, input.title().strip());
            statement.setLong(2, sku);
            statement.setLong(3, price);
            statement.setInt(4, input.totalQuantity());
            statement.setTimestamp(5, Timestamp.from(starts));
            statement.setTimestamp(6, Timestamp.from(ends));
            statement.setString(7, UUID.randomUUID().toString());
            statement.setLong(8, actor());
            return statement;
        }, key);
        return activity(Objects.requireNonNull(key.getKey()).longValue());
    }

    @Transactional(readOnly = true)
    public Activity activity(long id) {
        return activity(id, false);
    }

    private Activity activity(long id, boolean lock) {
        return jdbc.query("""
                SELECT id,title,sku_id,sale_price_cents,total_quantity,per_user_limit,starts_at,ends_at,epoch,
                       CASE WHEN CURRENT_TIMESTAMP(6)<starts_at THEN 'UPCOMING'
                            WHEN CURRENT_TIMESTAMP(6)>=ends_at THEN 'ENDED' ELSE 'OPEN' END window_state
                FROM flash_sale_activity WHERE id=?
                """ + (lock ? " FOR UPDATE" : ""), (row, index) -> new Activity(row.getString("id"),
                row.getString("title"), row.getString("sku_id"), row.getString("sale_price_cents"),
                row.getInt("total_quantity"), row.getInt("per_user_limit"),
                row.getTimestamp("starts_at").toInstant().toString(), row.getTimestamp("ends_at").toInstant().toString(),
                row.getString("epoch"), row.getString("window_state")), id).stream().findFirst().orElseThrow(Missing::new);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    @PreAuthorize("hasRole('BUYER')")
    public Attempt submit(long activityId) {
        long buyer = actor();
        if (jdbc.queryForList("SELECT id FROM app_user WHERE id=? AND enabled=TRUE AND role='BUYER' FOR SHARE",
                Long.class, buyer).isEmpty()) {
            throw new Missing();
        }
        var activity = activity(activityId, true);
        FlashSaleRebuildStore.requireOpen(jdbc,activityId);
        var existing = active(activityId, buyer);
        if (!existing.isEmpty()) {
            return sameEpoch(existing.getFirst(), activity);
        }
        if (!"OPEN".equals(activity.window())) {
            throw new Conflict("UPCOMING".equals(activity.window()) ? "FLASH_SALE_NOT_STARTED" : "FLASH_SALE_ENDED");
        }
        // The activity X lock serializes count+insert across instances. Existing attempts returned above consume no new slot.
        if(jdbc.queryForObject("""
                SELECT COUNT(*) FROM purchase_attempt WHERE activity_id=? AND qualification_held=TRUE AND order_id IS NULL
                """,Integer.class,activityId)>=loadPolicy.maxPending()) throw new FlashSaleLoadPolicy.QueueFull();
        // The unique active buyer arbitrates concurrent requests without a prior gap lock.
        jdbc.update("""
                INSERT INTO purchase_attempt(id,activity_id,buyer_id,epoch,sale_price_cents)
                SELECT ?,id,?,epoch,sale_price_cents FROM flash_sale_activity
                WHERE id=? AND epoch=? AND starts_at<=CURRENT_TIMESTAMP(6) AND ends_at>CURRENT_TIMESTAMP(6)
                ON DUPLICATE KEY UPDATE id=purchase_attempt.id
                """, UUID.randomUUID().toString(), buyer, activityId, activity.epoch());
        var accepted = active(activityId, buyer);
        if (accepted.isEmpty()) {
            throw new Conflict("FLASH_SALE_ENDED");
        }
        return sameEpoch(accepted.getFirst(), activity);
    }

    @Transactional(readOnly = true)
    @PreAuthorize("hasRole('BUYER')")
    public Attempt attempt(UUID id) {
        return jdbc.query("SELECT * FROM purchase_attempt WHERE id=? AND buyer_id=?",
                FlashSaleService::readAttempt, id.toString(), actor()).stream().findFirst().orElseThrow(Missing::new);
    }

    private List<Attempt> active(long activity, long buyer) {
        return jdbc.query("SELECT * FROM purchase_attempt WHERE activity_id=? AND active_buyer_id=?",
                FlashSaleService::readAttempt, activity, buyer);
    }

    private static Attempt sameEpoch(Attempt attempt, Activity activity) {
        if (!attempt.epoch().equals(activity.epoch())) {
            throw new Conflict("FLASH_SALE_EPOCH_CHANGED");
        }
        return attempt;
    }

    private static Attempt readAttempt(ResultSet row, int index) throws SQLException {
        return new Attempt(row.getString("id"), row.getString("activity_id"), row.getString("state"),
                row.getInt("quantity"), row.getString("sale_price_cents"), row.getString("epoch"),
                row.getTimestamp("created_at").toInstant().toString());
    }

    private static Instant time(String input) {
        try {
            var time = Instant.parse(input).truncatedTo(ChronoUnit.MICROS);
            if (time.isBefore(Instant.EPOCH.plusSeconds(1)) || !time.isBefore(Instant.parse("2038-01-01T00:00:00Z"))) {
                throw new Invalid();
            }
            return time;
        } catch (java.time.format.DateTimeParseException | NullPointerException invalid) {
            throw new Invalid();
        }
    }

    static long actor() {
        var authentication = (JwtAuthenticationToken) SecurityContextHolder.getContext().getAuthentication();
        return Long.parseLong(authentication.getToken().getSubject());
    }

    @Transactional(readOnly=true)
    public void requireAdmissionOpen(long activity) { FlashSaleRebuildStore.requireOpen(jdbc,activity); }
}
