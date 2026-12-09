package dev.commerceflow.trade.infrastructure;
import java.util.*;
import java.nio.file.*;
import java.time.Instant;
import org.testcontainers.containers.MySQLContainer;
import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import dev.commerceflow.trade.catalog.*;
import dev.commerceflow.trade.inventory.*;
public class Day20BrowserHarness {
 public static void main(String[] args)throws Exception{
  try(var db=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql")).withDatabaseName("cf_order_browser").withUsername("browser_test").withPassword("isolated-only")){
   db.start();Flyway.configure().dataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword()).locations("classpath:db/migration").load().migrate();
   System.setProperty("spring.datasource.url",db.getJdbcUrl());System.setProperty("spring.datasource.username",db.getUsername());System.setProperty("spring.datasource.password",db.getPassword());
   byte[] key=new byte[64];new java.security.SecureRandom().nextBytes(key);System.setProperty("commerceflow.jwt-secret-base64",Base64.getEncoder().encodeToString(key));
   int providerPort=ReturnFlowIT.startProvider(Base64.getEncoder().encodeToString(key));System.setProperty("commerceflow.payment.signing-key-base64",Base64.getEncoder().encodeToString(key));System.setProperty("commerceflow.payment.provider-url","http://127.0.0.1:"+providerPort);Runtime.getRuntime().addShutdownHook(new Thread(()->{if(ReturnFlowIT.providerProcess!=null)ReturnFlowIT.providerProcess.destroy();ReturnFlowIT.PROVIDER.stop();}));var app=new SpringApplication(dev.commerceflow.trade.TradeApplication.class);app.setAdditionalProfiles("database","payments");
   try(var ctx=app.run()){
    var jdbc=ctx.getBean(JdbcTemplate.class);var hash=new BCryptPasswordEncoder().encode("browser-fixture-only-123");
    jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES ('browser_admin',?,'ADMIN'),('browser_buyer',?,'BUYER')",hash,hash);
    long admin=jdbc.queryForObject("SELECT id FROM app_user WHERE login_name='browser_admin'",Long.class);
    var jwt=Jwt.withTokenValue("fixture-context").header("alg","HS512").subject(Long.toString(admin)).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(3600)).build();SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    var catalog=ctx.getBean(CatalogService.class);var p=catalog.create(new CatalogTypes.Create("Browser order fixture","Isolated temporary fixture"));long product=Long.parseLong(p.id());
    p=catalog.addSku(product,new CatalogTypes.SkuWrite("BROWSER-ORDER","Two-unit order fixture","1000",true,p.version()));long sku=Long.parseLong(p.skus().getFirst().id());
    catalog.edit(product,new CatalogTypes.Edit(p.title(),p.description(),true,p.version()));ctx.getBean(InventoryManagement.class).initialize(sku,new InventoryTypes.Initialize("5","Browser fixture count"));SecurityContextHolder.clearContext();
    Files.writeString(Path.of(".tools/day20/ready.json"),"{\"sku\":\""+sku+"\",\"product\":\""+product+"\"}");
    long until=System.currentTimeMillis()+3600000;while(!Files.exists(Path.of(".tools/day20/stop"))&&System.currentTimeMillis()<until)Thread.sleep(500);
    var result=new TreeMap<String,Object>();result.put("returns",jdbc.queryForObject("SELECT COUNT(*) FROM return_receipt",Long.class));result.put("refunds",jdbc.queryForList("SELECT state,return_state FROM trade_refund"));result.put("orders",jdbc.queryForObject("SELECT COUNT(*) FROM trade_order",Long.class));result.put("requests",jdbc.queryForObject("SELECT COUNT(*) FROM order_request",Long.class));result.put("outbox",jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox",Long.class));result.put("reserved",jdbc.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,sku));result.put("physical",jdbc.queryForObject("SELECT physical FROM inventory_stock WHERE sku_id=?",Long.class,sku));
    Files.writeString(Path.of(".tools/day20/browser-db.json"),new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result));
   }
  }
 }
}
