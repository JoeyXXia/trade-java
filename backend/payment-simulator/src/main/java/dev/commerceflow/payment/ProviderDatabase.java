package dev.commerceflow.payment;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import javax.sql.DataSource;
@Configuration(proxyBeanMethods=false) @Profile("provider") @EnableTransactionManagement
public class ProviderDatabase {
 @Bean @ConfigurationProperties("provider.database") DataSourceProperties providerProperties(){return new DataSourceProperties();}
 @Bean(destroyMethod="close") HikariDataSource providerDataSource(DataSourceProperties properties)throws java.sql.SQLException{
  var source=properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();source.setMaximumPoolSize(8);source.setConnectionTimeout(3000);source.setInitializationFailTimeout(5000);source.addDataSourceProperty("connectionTimeZone","UTC");source.addDataSourceProperty("forceConnectionTimeZoneToSession","true");
  try(var ignored=source.getConnection()){}catch(java.sql.SQLException e){source.close();throw e;}return source;
 }
 @Bean JdbcTemplate providerJdbc(DataSource source){return new JdbcTemplate(source);}
 @Bean PlatformTransactionManager providerTransactions(DataSource source){return new DataSourceTransactionManager(source);}
}
