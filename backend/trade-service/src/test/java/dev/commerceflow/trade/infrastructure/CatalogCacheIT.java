package dev.commerceflow.trade.infrastructure;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.catalog.*;
import dev.commerceflow.trade.catalog.CatalogTypes.*;
import io.lettuce.core.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"database","catalog-cache"}) @Testcontainers
class CatalogCacheIT {
    static final String PASSWORD=UUID.randomUUID().toString();
    @Container static final MySQLContainer<?> MYSQL=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql")).withDatabaseName("cf_cache").withUsername("cache_test").withPassword("container-only");
    @Container static final GenericContainer<?> REDIS=new GenericContainer<>(TestImages.locked("REDIS_IMAGE","redis")).withExposedPorts(6379).withCommand("redis-server","--requirepass",PASSWORD).waitingFor(Wait.forLogMessage(".*Ready to accept connections.*",1));
    @DynamicPropertySource static void props(DynamicPropertyRegistry p){
        if(!MYSQL.isRunning())MYSQL.start();if(!REDIS.isRunning())REDIS.start();
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword);
        byte[] key=new byte[64];new java.security.SecureRandom().nextBytes(key);p.add("commerceflow.jwt-secret-base64",()->Base64.getEncoder().encodeToString(key));
        p.add("commerceflow.cache.host",REDIS::getHost);p.add("commerceflow.cache.port",()->REDIS.getMappedPort(6379));p.add("commerceflow.cache.password",()->PASSWORD);
        p.add("commerceflow.cache.repair-delay-ms",()->3600000);
    }
    @Autowired CatalogCache cache;
    @Autowired CatalogReads reads;
    @Autowired CatalogService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager manager;
    long id,sku,actor;
    RedisClient client;
    io.lettuce.core.api.StatefulRedisConnection<String,String> redis;
    String key(){return "cf:catalog:v1:{"+id+"}:data";}
    void tx(Runnable action){new TransactionTemplate(manager).executeWithoutResult(s->action.run());}
    @BeforeEach void fixture(){
        String name="cache"+UUID.randomUUID().toString().replace("-","");
        jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES (?,'fixture-only','ADMIN')",name);
        actor=jdbc.queryForObject("SELECT id FROM app_user WHERE login_name=?",Long.class,name);
        var jwt=Jwt.withTokenValue("test-context-only").header("alg","HS512").subject(Long.toString(actor)).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        var product=service.create(new Create(name,"fixture"));id=Long.parseLong(product.id());
        product=service.addSku(id,new SkuWrite(name,"sku","100",true,product.version()));sku=Long.parseLong(product.skus().getFirst().id());
        service.edit(id,new Edit(name,"fixture",true,product.version()));
        client=RedisClient.create(RedisURI.Builder.redis(REDIS.getHost(),REDIS.getMappedPort(6379)).withPassword(PASSWORD.toCharArray()).withTimeout(Duration.ofSeconds(5)).build());redis=client.connect();cache.repair();
    }
    @AfterEach void cleanup(){SecurityContextHolder.clearContext();if(redis!=null)redis.close();if(client!=null)client.shutdown();}
    @Test void hitNegativeEntryAndJitteredExpiryAreRealRedisValues()throws Exception{
        var first=reads.detail(id);assertThat(redis.sync().pttl(key())).isBetween(29000L,40000L);
        assertThat(cache.read(id,()->{throw new AssertionError("cache should hit");})).isEqualTo(first);
        long missing=id+1000000;
        assertThatThrownBy(()->reads.detail(missing)).isInstanceOf(Missing.class);
        assertThatThrownBy(()->cache.read(missing,()->{throw new AssertionError("negative should hit");})).isInstanceOf(Missing.class);
        assertThat(redis.sync().pttl("cf:catalog:v1:{"+missing+"}:data")).isBetween(1L,3000L);
        redis.sync().psetex(key(),100,"broken-json");assertThat(reads.detail(id)).isEqualTo(first);
    }
    @Test void invalidationIsAfterCommitRollbackKeepsCacheAndQuoteUsesDatabase(){
        var old=reads.detail(id);
        assertThatThrownBy(()->tx(()->{service.editSku(id,sku,new SkuWrite(old.skus().getFirst().skuCode(),"new","900",true,old.version()));assertThat(redis.sync().exists(key())).isOne();throw new IllegalStateException("rollback fixture");})).isInstanceOf(IllegalStateException.class);
        assertThat(reads.detail(id)).isEqualTo(old);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_cache_repair",Long.class)).isZero();
        // Deliberately seed a valid old cache after the write to simulate bounded stale display.
        service.editSku(id,sku,new SkuWrite(old.skus().getFirst().skuCode(),"new","900",true,old.version()));
        assertThat(redis.sync().exists(key())).isZero();
        try{redis.sync().setex(key(),20,json.writeValueAsString(new CatalogCache.Entry(old,false,System.currentTimeMillis()+20000)));}catch(Exception e){throw new AssertionError(e);}
        assertThat(reads.detail(id).skus().getFirst().priceCents()).isEqualTo("100");
        assertThat(service.quote(sku,2).totalCents()).isEqualTo("1800");
        cache.repair();assertThat(reads.detail(id).skus().getFirst().priceCents()).isEqualTo("900");
        var current=service.adminDetail(id);service.edit(id,new Edit(current.title(),current.description(),false,current.version()));
        assertThatThrownBy(()->reads.detail(id)).isInstanceOf(Missing.class);
    }
    @Test void redisPauseLeavesDurableRepairAndDatabaseFallbackThenConverges()throws Exception{
        var old=reads.detail(id);REDIS.execInContainer("redis-cli","-a",PASSWORD,"CLIENT","PAUSE","2500","ALL");
        service.edit(id,new Edit("changed",old.description(),true,old.version()));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_cache_repair WHERE product_id=?",Long.class,id)).isPositive();
        assertThat(reads.detail(id).title()).isEqualTo("changed");
        Thread.sleep(2600);cache.repair();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_cache_repair WHERE product_id=?",Long.class,id)).isZero();
        assertThat(reads.detail(id).title()).isEqualTo("changed");
    }
    @Test void oldReadFinishingAfterInvalidationCannotRefillOldGeneration()throws Exception{
        var loaded=new CountDownLatch(1);var finish=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var future=executor.submit(()->cache.read(id,()->{var old=service.detail(id);loaded.countDown();try{if(!finish.await(10,TimeUnit.SECONDS))throw new AssertionError("finish timeout");}catch(InterruptedException e){throw new AssertionError(e);}return old;}));
            try{assertThat(loaded.await(10,TimeUnit.SECONDS)).isTrue();var old=service.adminDetail(id);service.edit(id,new Edit("new-title",old.description(),true,old.version()));}
            finally{finish.countDown();}
            assertThat(future.get(10,TimeUnit.SECONDS).title()).isNotEqualTo("new-title");
            assertThat(redis.sync().exists(key())).isZero();assertThat(reads.detail(id).title()).isEqualTo("new-title");
        }
    }
    @Test void slowMissingLoadDoesNotRestartItsThreeSecondTtl(){
        long absent=id+2000000;
        assertThatThrownBy(()->cache.read(absent,()->{try{Thread.sleep(3100);}catch(InterruptedException e){throw new AssertionError(e);}throw new Missing();})).isInstanceOf(Missing.class);
        assertThat(redis.sync().exists("cf:catalog:v1:{"+absent+"}:data")).isZero();
    }
}
