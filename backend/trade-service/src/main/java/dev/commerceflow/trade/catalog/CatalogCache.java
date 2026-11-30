package dev.commerceflow.trade.catalog;

import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lettuce.core.*;
import io.lettuce.core.api.StatefulRedisConnection;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;
import static dev.commerceflow.trade.catalog.CatalogTypes.*;

@Component @Profile("database & catalog-cache") @EnableScheduling
public class CatalogCache {
    private final RedisClient client;
    private volatile StatefulRedisConnection<String,String> connection;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Object[] stripes=new Object[64];
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(CatalogCache.class);
    public record Entry(Product product,boolean missing,long deadline) {}
    public CatalogCache(JdbcTemplate jdbc,ObjectMapper json,
        @Value("${commerceflow.cache.host}") String host,@Value("${commerceflow.cache.port:16379}") int port,
        @Value("${commerceflow.cache.password}") String password){
        this.jdbc=jdbc;this.json=json;
        jdbc.queryForList("SELECT id,product_id FROM catalog_cache_repair LIMIT 0");
        if(password.isBlank())throw new IllegalArgumentException("Cache password required");
        client=RedisClient.create(RedisURI.Builder.redis(host,port).withPassword(password.toCharArray()).withTimeout(Duration.ofMillis(250)).build());
        client.setOptions(ClientOptions.builder().requestQueueSize(128)
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(250)).build()).build());
        Arrays.setAll(stripes,i->new Object());
    }
    private synchronized StatefulRedisConnection<String,String> connection(){
        if(connection==null)connection=client.connect();return connection;
    }
    private String data(long id){return "cf:catalog:v1:{"+id+"}:data";}
    private String generation(long id){return "cf:catalog:v1:{"+id+"}:generation";}
    private <T> T optional(Supplier<T> operation,T fallback){
        try{return operation.get();}catch(RuntimeException e){LOG.warn("Catalog cache unavailable; using database or pending repair");return fallback;}
    }
    private long now(){var t=connection().sync().time();return Long.parseLong(t.get(0))*1000+Long.parseLong(t.get(1))/1000;}
    private Entry cached(long id){
        return optional(()->{String value=connection().sync().get(data(id));if(value==null)return null;
            try{var entry=json.readValue(value,Entry.class);if(entry.deadline()<=now())return null;
                if(!entry.missing()&&(entry.product()==null||!entry.product().published()||!Long.toString(id).equals(entry.product().id())))return null;
                return entry;
            }catch(java.io.IOException e){connection().sync().del(data(id));return null;}
        },null);
    }
    private Product result(Entry entry){if(entry.missing())throw new Missing();return entry.product();}
    public Product read(long id,Supplier<Product> loader){
        Entry hit=cached(id);if(hit!=null)return result(hit);
        // Bounded process-local single flight. Other instances may still load concurrently.
        synchronized(stripes[Math.floorMod(Long.hashCode(id),stripes.length)]){
            hit=cached(id);if(hit!=null)return result(hit);
            String token=optional(()->connection().sync().eval("local g=redis.call('GET',KEYS[1]); if not g then g=ARGV[1]; redis.call('SET',KEYS[1],g,'EX',60) end; return g",ScriptOutputType.VALUE,new String[]{generation(id)},UUID.randomUUID().toString()),null);
            long started=token==null?0:optional(this::now,0L);
            Product product=null;boolean missing=false;
            try{product=loader.get();}catch(Missing e){missing=true;}
            int ttl=missing?3000:30000+java.util.concurrent.ThreadLocalRandom.current().nextInt(10001);
            var entry=new Entry(product,missing,started+ttl);
            if(token!=null && started>0)optional(()->{
                try{return connection().sync().eval("local t=redis.call('TIME'); local n=t[1]*1000+math.floor(t[2]/1000); local ttl=tonumber(ARGV[2])-n; if ttl>0 and redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('SET',KEYS[2],ARGV[3],'PX',ttl) end; return nil",ScriptOutputType.VALUE,new String[]{generation(id),data(id)},token,Long.toString(entry.deadline()),json.writeValueAsString(entry));}
                catch(java.io.IOException e){return null;}
            },null);
            return result(entry);
        }
    }
    public void changed(long id){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Cache invalidation requires transaction");
        jdbc.update("INSERT INTO catalog_cache_repair(id,product_id) VALUES (?,?)",UUID.randomUUID().toString(),id);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){invalidate(id);}
        });
    }
    private boolean invalidate(long id){
        return optional(()->{connection().sync().eval("redis.call('SET',KEYS[1],ARGV[1],'EX',60); redis.call('DEL',KEYS[2]); return 1",ScriptOutputType.INTEGER,new String[]{generation(id),data(id)},UUID.randomUUID().toString());return true;},false);
    }
    @Scheduled(fixedDelayString="${commerceflow.cache.repair-delay-ms:5000}",initialDelayString="${commerceflow.cache.repair-delay-ms:5000}")
    public void repair(){
        for(var row:jdbc.queryForList("SELECT id,product_id FROM catalog_cache_repair ORDER BY created_at,id LIMIT 50")){
            if(invalidate(((Number)row.get("product_id")).longValue()))jdbc.update("DELETE FROM catalog_cache_repair WHERE id=?",row.get("id"));
            else break;
        }
    }
    @PreDestroy public void close(){if(connection!=null)connection.close();client.shutdown();}
}
