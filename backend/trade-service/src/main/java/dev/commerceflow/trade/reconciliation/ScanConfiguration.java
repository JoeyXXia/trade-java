package dev.commerceflow.trade.reconciliation;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
@Configuration(proxyBeanMethods=false) @Profile("database")
public class ScanConfiguration {
 @Bean ScanCoordinator scanCoordinator(JdbcTemplate jdbc,PlatformTransactionManager manager,@Value("${commerceflow.scans.lease-seconds:30}") int seconds){return new ScanCoordinator(jdbc,manager,seconds);}
}
