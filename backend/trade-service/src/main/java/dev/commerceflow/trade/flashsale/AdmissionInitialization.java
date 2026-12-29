package dev.commerceflow.trade.flashsale;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("database & flash-sale-admission")
public class AdmissionInitialization {
    private final JdbcTemplate jdbc;

    public AdmissionInitialization(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.queryForList("SELECT redis_initialization_started FROM flash_sale_activity LIMIT 0");
    }

    @Transactional
    public boolean claim(String activity, String epoch) {
        return jdbc.update("""
                UPDATE flash_sale_activity SET redis_initialization_started=TRUE
                WHERE id=? AND epoch=? AND redis_initialization_started=FALSE AND admission_phase='OPEN'
                """, activity, epoch) == 1;
    }
}
