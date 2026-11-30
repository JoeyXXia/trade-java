package dev.commerceflow.trade.infrastructure;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import com.fasterxml.jackson.databind.*;
import dev.commerceflow.trade.inventory.InventoryReservations;
import dev.commerceflow.trade.inventory.InventoryTypes.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("database") @Testcontainers
class InventoryReservationsIT {
    @Container static final MySQLContainer<?> MYSQL=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql"))
        .withDatabaseName("cf_inventory").withUsername("inventory_test").withPassword("container-only-test-password");
    @DynamicPropertySource static void database(DynamicPropertyRegistry p){
        if(!MYSQL.isRunning())MYSQL.start();
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword()).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        p.add("spring.datasource.url",MYSQL::getJdbcUrl);p.add("spring.datasource.username",MYSQL::getUsername);p.add("spring.datasource.password",MYSQL::getPassword);
        byte[] key=new byte[64];new java.security.SecureRandom().nextBytes(key);String secret=Base64.getEncoder().encodeToString(key);p.add("commerceflow.jwt-secret-base64",()->secret);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @Autowired InventoryReservations reservations;
    private static final AtomicLong ORDER=new AtomicLong(100000);
    record Attempt(long orderId,String outcome,long nanos) {}
    String failure(RuntimeException error){
        Throwable cause=error;while(cause.getCause()!=null)cause=cause.getCause();
        if(cause instanceof java.sql.SQLTransientConnectionException)return "POOL_TIMEOUT";
        return "UNEXPECTED:"+error.getClass().getSimpleName()+":"+(cause instanceof java.sql.SQLException sql?sql.getSQLState():cause.getClass().getSimpleName());
    }
    List<Attempt> wave(int count,java.util.function.IntFunction<Attempt> action)throws Exception{
        var ready=new CountDownLatch(count);var start=new CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var futures=new ArrayList<Future<Attempt>>();
            for(int i=0;i<count;i++){final int index=i;futures.add(executor.submit(()->{
                ready.countDown();if(!start.await(60,TimeUnit.SECONDS))throw new TimeoutException("start barrier");
                return action.apply(index);
            }));}
            try{assertThat(ready.await(60,TimeUnit.SECONDS)).as("all virtual tasks ready").isTrue();}
            finally{start.countDown();}
            var result=new ArrayList<Attempt>();
            try{for(var future:futures)result.add(future.get(90,TimeUnit.SECONDS));}
            finally{futures.forEach(f->f.cancel(true));}
            return result;
        }
    }
    @ParameterizedTest @ValueSource(ints={100,200,500})
    void contentionGradientsReconcileCommittedFacts(int concurrency)throws Exception{
        int capacity=concurrency/4;var f=fixture(capacity,capacity,0);
        long a=f.skus().get(0),b=f.skus().get(1),empty=f.skus().get(2);
        long begin=System.nanoTime();
        var attempts=wave(concurrency,i->{
            long id=order(),started=System.nanoTime();String outcome;
            var lines=i%5==0?List.of(new Line(a,1),new Line(empty,1)):
                i%2==0?List.of(new Line(a,1),new Line(b,1)):List.of(new Line(b,1),new Line(a,1));
            try{outcome=tx(()->reservations.reserve(id,f.buyer().id(),lines)).state();}
            catch(Conflict e){outcome=e.code;}
            catch(RuntimeException e){outcome=failure(e);}
            return new Attempt(id,outcome,System.nanoTime()-started);
        });
        long elapsed=System.nanoTime()-begin;
        var classified=new TreeMap<String,Long>();attempts.forEach(a1->classified.merge(a1.outcome(),1L,Long::sum));
        var times=attempts.stream().mapToLong(Attempt::nanos).sorted().toArray();
        System.out.printf(Locale.ROOT,"DAY10 concurrency=%d capacity=%d elapsedMs=%.3f p50Ms=%.3f p95Ms=%.3f outcomes=%s%n",
            concurrency,capacity,elapsed/1e6,times[(int)Math.ceil(concurrency*.50)-1]/1e6,times[(int)Math.ceil(concurrency*.95)-1]/1e6,classified);
        assertThat(classified.keySet()).allMatch(x->Set.of("RESERVED","INSUFFICIENT_STOCK","POOL_TIMEOUT").contains(x));
        long committed=classified.getOrDefault("RESERVED",0L);
        assertThat(committed).isBetween(1L,(long)capacity);
        if(classified.getOrDefault("POOL_TIMEOUT",0L)==0)assertThat(committed).isEqualTo((long)capacity);
        assertThat(classified.getOrDefault("INSUFFICIENT_STOCK",0L)+classified.getOrDefault("POOL_TIMEOUT",0L)).isEqualTo((long)concurrency-committed);
        balance(a,capacity,committed);balance(b,capacity,committed);balance(empty,0,0);
        for(var attempt:attempts)if(!attempt.outcome().equals("RESERVED"))noOrder(attempt.orderId());
        reconcileStoredFacts();
        var winners=attempts.stream().filter(x->x.outcome().equals("RESERVED")).toList();
        var releases=wave(concurrency,i->{
            long id=winners.get(i%winners.size()).orderId();long started=System.nanoTime();
            String outcome;try{outcome=tx(()->reservations.release(id,"Day10 duplicate release")).state();}
            catch(RuntimeException e){outcome=failure(e);}
            return new Attempt(id,outcome,System.nanoTime()-started);
        });
        var releaseCounts=new TreeMap<String,Long>();releases.forEach(x->releaseCounts.merge(x.outcome(),1L,Long::sum));
        System.out.printf("DAY10 concurrency=%d releaseOutcomes=%s%n",concurrency,releaseCounts);
        assertThat(releases).allMatch(x->Set.of("RELEASED","POOL_TIMEOUT").contains(x.outcome()));
        for(var winner:winners)assertThat(scalar("SELECT COUNT(*) FROM inventory_reservation WHERE order_id=? AND state='RELEASED'",winner.orderId())).isOne();
        balance(a,capacity,0);balance(b,capacity,0);balance(empty,0,0);reconcileStoredFacts();
        assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE sku_id IN (?,?) AND kind='RELEASE'",a,b)).isEqualTo(committed*2L);
        System.out.printf("DAY10 concurrency=%d releaseRequests=%d uniqueOrders=%d allOrdersReleased=true balancesReconciled=true%n",concurrency,releases.size(),winners.size());
    }
    record User(long id,String token){@Override public String toString(){return "User[id="+id+",token=REDACTED]";}}
    record Fixture(User admin,User buyer,List<Long> skus) {}
    String unique(){return "u"+UUID.randomUUID().toString().replace("-","");}
    long order(){return ORDER.incrementAndGet();}
    User user(String role)throws Exception{
        var body=Map.of("loginName",unique(),"password","fixture-password-123");
        assertThat(http.postForEntity("/api/auth/register",body,String.class).getStatusCode().value()).isEqualTo(201);
        var response=http.postForEntity("/api/auth/login",body,String.class);assertThat(response.getStatusCode().value()).isEqualTo(200);
        var value=json.readTree(response.getBody());long id=value.path("user").path("id").asLong();jdbc.update("UPDATE app_user SET role=? WHERE id=?",role,id);
        return new User(id,value.path("accessToken").asText());
    }
    ResponseEntity<String> call(User user,HttpMethod method,String path,Object body){
        var h=new HttpHeaders();h.setBearerAuth(user.token());h.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(path,method,new HttpEntity<>(body,h),String.class);
    }
    String stockPath(long sku){return "/api/admin/inventory/skus/"+sku;}
    JsonNode expect(ResponseEntity<String> response,int status)throws Exception{
        assertThat(response.getStatusCode().value()).isEqualTo(status);return json.readTree(response.getBody());
    }
    Fixture fixture(long... physical)throws Exception{
        var admin=user("ADMIN");var buyer=user("BUYER");var products=new ArrayList<Long>();
        for(int i=0;i<physical.length;i++){
            String title=unique();jdbc.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",title,admin.id(),admin.id());
            products.add(jdbc.queryForObject("SELECT id FROM catalog_product WHERE title=?",Long.class,title));
        }
        var skus=new ArrayList<Long>();
        for(int i=0;i<physical.length;i++){
            String code=unique();long parent=products.get(products.size()-1-i); // Parent order deliberately opposes SKU order.
            jdbc.update("INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,?,'fixture',100,?,?)",parent,code,admin.id(),admin.id());
            long sku=jdbc.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?",Long.class,code);skus.add(sku);
            expect(call(admin,HttpMethod.POST,stockPath(sku),Map.of("physical",Long.toString(physical[i]),"reason","Initial count")),201);
        }
        return new Fixture(admin,buyer,List.copyOf(skus));
    }
    <T> T tx(Supplier<T> action){return new TransactionTemplate(transactions).execute(status->action.get());}
    long scalar(String sql,Object...args){return jdbc.queryForObject(sql,Long.class,args);}
    @AfterEach void reconcileStoredFacts(){
        assertThat(scalar("SELECT COUNT(*) FROM inventory_stock s LEFT JOIN (SELECT sku_id,SUM(quantity) AS held FROM inventory_reservation_line WHERE state='RESERVED' GROUP BY sku_id) r ON r.sku_id=s.sku_id WHERE s.reserved<>COALESCE(r.held,0)")).isZero();
        assertThat(scalar("SELECT COUNT(*) FROM inventory_reservation_line l JOIN inventory_reservation r ON r.order_id=l.order_id WHERE l.state<>r.state")).isZero();
        assertThat(scalar("SELECT COUNT(*) FROM inventory_stock s LEFT JOIN inventory_event e ON e.sku_id=s.sku_id AND e.stock_version=s.version WHERE e.id IS NULL OR e.after_physical<>s.physical OR e.after_reserved<>s.reserved")).isZero();
        assertThat(scalar("SELECT COUNT(*) FROM (SELECT s.sku_id FROM inventory_stock s JOIN inventory_event e ON e.sku_id=s.sku_id GROUP BY s.sku_id,s.version HAVING COUNT(*)<>s.version+1) gaps")).isZero();
    }
    void balance(long sku,long physical,long reserved){
        var row=jdbc.queryForMap("SELECT physical,reserved,physical-reserved available FROM inventory_stock WHERE sku_id=?",sku);
        assertThat(((Number)row.get("physical")).longValue()).isEqualTo(physical);
        assertThat(((Number)row.get("reserved")).longValue()).isEqualTo(reserved);
        assertThat(((Number)row.get("available")).longValue()).isEqualTo(physical-reserved);
    }
    void noOrder(long id){assertThat(scalar("SELECT COUNT(*) FROM inventory_reservation WHERE order_id=?",id)).isZero();assertThat(scalar("SELECT COUNT(*) FROM inventory_reservation_line WHERE order_id=?",id)).isZero();assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id=?",id)).isZero();}
    String tryReserve(long id,Fixture fixture,List<Line> lines,CyclicBarrier barrier)throws Exception{
        barrier.await(10,TimeUnit.SECONDS);
        try{return tx(()->reservations.reserve(id,fixture.buyer().id(),lines)).state();}
        catch(Conflict conflict){return conflict.code;}
    }

    @Test void initializationAdjustmentReasonVersionAndActorAreRealHttpContracts()throws Exception{
        var f=fixture(10);long sku=f.skus().getFirst();
        var first=expect(call(f.admin(),HttpMethod.GET,stockPath(sku),null),200);
        assertThat(first.path("physical").asText()).isEqualTo("10");assertThat(first.path("available").asText()).isEqualTo("10");
        var response=call(f.admin(),HttpMethod.PUT,stockPath(sku)+"?actorUserId="+f.buyer().id(),Map.of("physical","12","version","0","reason","Receipt after recount"));
        expect(response,200);balance(sku,12,0);
        var events=expect(call(f.admin(),HttpMethod.GET,stockPath(sku)+"/events",null),200);
        assertThat(events.get(0).path("actorUserId").asText()).isEqualTo(Long.toString(f.admin().id()));
        assertThat(events.get(0).path("traceId").asText()).isEqualTo(response.getHeaders().getFirst("X-Trace-Id"));
        assertThat(events.get(0).path("reason").asText()).isEqualTo("Receipt after recount");
        assertThat(events.get(0).path("beforePhysical").asText()).isEqualTo("10");assertThat(events.get(0).path("afterPhysical").asText()).isEqualTo("12");
        expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical","15","version","0","reason","stale")),409);
        expect(call(f.admin(),HttpMethod.POST,stockPath(sku),Map.of("physical","100","reason","duplicate")),409);
        balance(sku,12,0);assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE sku_id=?",sku)).isEqualTo(2);
    }
    @Test void invalidReasonsScalarCoercionUnauthorizedActorsAndPhantomReserveAreRejected()throws Exception{
        var f=fixture(10);long sku=f.skus().getFirst();
        for(Object physical:List.of(-1,12,1.5,"-1","01","9223372036854775808","1.5","1e2"))
            expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical",physical,"version","0","reason","count")),400);
        for(String reason:List.of("","   ","r".repeat(256)))expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical","9","version","0","reason",reason)),400);
        expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical","9","version","0","reason",123)),400);
        expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical","9","version",0,"reason","count")),400);
        expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical","9","version","0","reason","count","actorUserId",f.admin().id())),400);
        expect(call(f.buyer(),HttpMethod.PUT,stockPath(sku),Map.of("physical","9","version","0","reason","fake")),403);
        expect(call(user("OPERATOR"),HttpMethod.GET,stockPath(sku),null),403);
        assertThat(http.getForEntity(stockPath(sku),String.class).getStatusCode().value()).isEqualTo(401);
        expect(call(f.admin(),HttpMethod.GET,stockPath(sku)+"/events?limit=101",null),400);
        expect(call(f.buyer(),HttpMethod.POST,"/api/inventory/reservations",Map.of("orderId",order(),"buyerId",f.buyer().id())),404);
        balance(sku,10,0);assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE sku_id=?",sku)).isEqualTo(1);
    }
    @Test void sameOrderReplaysAreCanonicalAndNeverReacquireReleasedStock()throws Exception{
        var f=fixture(5,5);long id=order();long a=f.skus().get(0),b=f.skus().get(1);
        var first=tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(b,2),new Line(a,1))));
        var repeat=tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(a,1),new Line(b,2))));assertThat(repeat).isEqualTo(first);
        assertThatThrownBy(()->tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(a,2),new Line(b,2))))).isInstanceOf(Conflict.class);
        assertThatThrownBy(()->tx(()->reservations.reserve(id,f.admin().id(),List.of(new Line(a,1),new Line(b,2))))).isInstanceOf(Conflict.class);
        balance(a,5,1);balance(b,5,2);assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id=?",id)).isEqualTo(2);
        var released=tx(()->reservations.release(id,"Cancellation confirmed"));assertThat(released.state()).isEqualTo("RELEASED");
        assertThat(tx(()->reservations.release(id,"Retry cancellation"))).isEqualTo(released);
        assertThat(tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(b,2),new Line(a,1))))).isEqualTo(released);
        balance(a,5,0);balance(b,5,0);assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id=?",id)).isEqualTo(4);
    }
    @Test void twoOrdersCompetingForTheLastUnitHaveExactlyOneWinner()throws Exception{
        var f=fixture(1);long sku=f.skus().getFirst();var barrier=new CyclicBarrier(2);long oneId=order(),twoId=order();
        try(var pool=Executors.newFixedThreadPool(2)){
            var one=pool.submit(()->tryReserve(oneId,f,List.of(new Line(sku,1)),barrier));
            var two=pool.submit(()->tryReserve(twoId,f,List.of(new Line(sku,1)),barrier));
            assertThat(List.of(one.get(25,TimeUnit.SECONDS),two.get(25,TimeUnit.SECONDS))).containsExactlyInAnyOrder("RESERVED","INSUFFICIENT_STOCK");
        }
        balance(sku,1,1);assertThat(scalar("SELECT COUNT(*) FROM inventory_reservation WHERE order_id IN (?,?)",oneId,twoId)).isEqualTo(1);
        assertThat(scalar("SELECT SUM(quantity) FROM inventory_reservation_line WHERE sku_id=?",sku)).isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE sku_id=? AND kind='RESERVE'",sku)).isEqualTo(1);
    }
    @Test void reverseSkuRequestsAndConcurrentSameOrderRetriesKeepOneHoldPerLine()throws Exception{
        var f=fixture(3,3);long a=f.skus().get(0),b=f.skus().get(1),id=order();var barrier=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)){
            var one=pool.submit(()->tryReserve(id,f,List.of(new Line(a,1),new Line(b,2)),barrier));
            var two=pool.submit(()->tryReserve(id,f,List.of(new Line(b,2),new Line(a,1)),barrier));
            assertThat(List.of(one.get(25,TimeUnit.SECONDS),two.get(25,TimeUnit.SECONDS))).containsOnly("RESERVED");
        }
        balance(a,3,1);balance(b,3,2);assertThat(scalar("SELECT COUNT(*) FROM inventory_reservation_line WHERE order_id=?",id)).isEqualTo(2);
        assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id=?",id)).isEqualTo(2);
        var limited=fixture(1,1);long c=limited.skus().get(0),d=limited.skus().get(1);var start=new CyclicBarrier(2);long x=order(),y=order();
        try(var pool=Executors.newFixedThreadPool(2)){
            var one=pool.submit(()->tryReserve(x,limited,List.of(new Line(c,1),new Line(d,1)),start));
            var two=pool.submit(()->tryReserve(y,limited,List.of(new Line(d,1),new Line(c,1)),start));
            assertThat(List.of(one.get(25,TimeUnit.SECONDS),two.get(25,TimeUnit.SECONDS))).containsExactlyInAnyOrder("RESERVED","INSUFFICIENT_STOCK");
        }
        balance(c,1,1);balance(d,1,1);assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id IN (?,?)",x,y)).isEqualTo(2);
    }
    @Test void insufficientSecondSkuAndFailureAfterReserveRollBackEveryWrite()throws Exception{
        var f=fixture(5,0);long a=f.skus().get(0),b=f.skus().get(1),id=order();
        assertThatThrownBy(()->tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(b,1),new Line(a,1))))).isInstanceOf(Conflict.class);
        noOrder(id);balance(a,5,0);balance(b,0,0);assertThat(scalar("SELECT version FROM inventory_stock WHERE sku_id=?",a)).isZero();
        jdbc.execute("CREATE TABLE IF NOT EXISTS fixture_order_work(id BIGINT PRIMARY KEY)");long outerId=order();
        assertThatThrownBy(()->tx(()->{
            jdbc.update("INSERT INTO fixture_order_work(id) VALUES (?)",outerId);
            reservations.reserve(outerId,f.buyer().id(),List.of(new Line(a,2)));
            throw new IllegalStateException("failure after inventory");
        })).isInstanceOf(IllegalStateException.class);
        noOrder(outerId);balance(a,5,0);assertThat(scalar("SELECT COUNT(*) FROM fixture_order_work WHERE id=?",outerId)).isZero();
        assertThatThrownBy(()->reservations.reserve(order(),f.buyer().id(),List.of(new Line(a,1)))).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(()->reservations.release(outerId,"confirmed")).isInstanceOf(IllegalTransactionStateException.class);
    }
    @Test void differentSkuSetsSharingOppositeProductParentsBothComplete()throws Exception{
        var f=fixture(2,2,2,2);long a=f.skus().get(0),b=f.skus().get(1),c=f.skus().get(2),d=f.skus().get(3);
        long firstParent=scalar("SELECT product_id FROM catalog_sku WHERE id=?",a),secondParent=scalar("SELECT product_id FROM catalog_sku WHERE id=?",b);
        jdbc.update("UPDATE catalog_sku SET product_id=? WHERE id=?",secondParent,c);
        jdbc.update("UPDATE catalog_sku SET product_id=? WHERE id=?",firstParent,d);
        var start=new CyclicBarrier(2);long x=order(),y=order();
        try(var pool=Executors.newFixedThreadPool(2)){
            var one=pool.submit(()->tryReserve(x,f,List.of(new Line(a,1),new Line(b,1)),start));
            var two=pool.submit(()->tryReserve(y,f,List.of(new Line(c,1),new Line(d,1)),start));
            assertThat(List.of(one.get(25,TimeUnit.SECONDS),two.get(25,TimeUnit.SECONDS))).containsExactly("RESERVED","RESERVED");
        }
        for(long sku:f.skus())balance(sku,2,1);
        assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id IN (?,?)",x,y)).isEqualTo(4);
    }
    @Test void stockCannotBeReducedBelowHoldsAndReleasesAreAtomicAndIdempotent()throws Exception{
        var f=fixture(10);long sku=f.skus().getFirst(),id=order();tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(sku,4))));
        expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical","3","version","1","reason","bad count")),409);
        balance(sku,10,4);
        expect(call(f.admin(),HttpMethod.PUT,stockPath(sku),Map.of("physical","4","version","1","reason","counted four")),200);balance(sku,4,4);
        var gate=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)){
            var one=pool.submit(()->{gate.await(10,TimeUnit.SECONDS);return tx(()->reservations.release(id,"Cancellation confirmed"));});
            var two=pool.submit(()->{gate.await(10,TimeUnit.SECONDS);return tx(()->reservations.release(id,"Cancellation confirmed"));});
            assertThat(one.get(25,TimeUnit.SECONDS)).isEqualTo(two.get(25,TimeUnit.SECONDS));
        }
        balance(sku,4,0);assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id=? AND kind='RELEASE'",id)).isEqualTo(1);
        assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE sku_id=?",sku)).isEqualTo(scalar("SELECT version+1 FROM inventory_stock WHERE sku_id=?",sku));
    }
    @Test void auditFailureRollsBackAdjustmentAndMidwayRelease()throws Exception{
        var f=fixture(5,5);long a=f.skus().get(0),b=f.skus().get(1),id=order();
        jdbc.execute("ALTER TABLE inventory_event ADD CONSTRAINT fixture_reject_inventory_event CHECK (sku_id<>"+a+" OR kind<>'ADJUST')");
        try{
            expect(call(f.admin(),HttpMethod.PUT,stockPath(a),Map.of("physical","9","version","0","reason","audit must succeed")),503);
            balance(a,5,0);assertThat(scalar("SELECT version FROM inventory_stock WHERE sku_id=?",a)).isZero();
        }finally{jdbc.execute("ALTER TABLE inventory_event DROP CHECK fixture_reject_inventory_event");}
        tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(a,1),new Line(b,2))));
        jdbc.execute("ALTER TABLE inventory_event ADD CONSTRAINT fixture_reject_release CHECK (sku_id<>"+b+" OR kind<>'RELEASE')");
        try{
            assertThatThrownBy(()->tx(()->reservations.release(id,"confirmed cancellation"))).isInstanceOf(org.springframework.dao.DataAccessException.class);
            balance(a,5,1);balance(b,5,2);assertThat(scalar("SELECT COUNT(*) FROM inventory_event WHERE order_id=? AND kind='RELEASE'",id)).isZero();
            assertThat(jdbc.queryForObject("SELECT state FROM inventory_reservation WHERE order_id=?",String.class,id)).isEqualTo("RESERVED");
            assertThat(scalar("SELECT COUNT(*) FROM inventory_reservation_line WHERE order_id=? AND state='RESERVED'",id)).isEqualTo(2);
        }finally{jdbc.execute("ALTER TABLE inventory_event DROP CHECK fixture_reject_release");}
        tx(()->reservations.release(id,"confirmed cancellation"));balance(a,5,0);balance(b,5,0);
    }
    @Test void invalidDuplicateMissingAndUnsellableLinesLeaveNoPartialReservations()throws Exception{
        var f=fixture(2,2);long a=f.skus().get(0),b=f.skus().get(1);
        var invalid=List.of(List.<Line>of(),List.of(new Line(a,0)),List.of(new Line(a,1000)),List.of(new Line(a,1),new Line(a,1)));
        for(var lines:invalid){long id=order();assertThatThrownBy(()->tx(()->reservations.reserve(id,f.buyer().id(),lines))).isInstanceOf(Invalid.class);noOrder(id);}
        long missing=order();assertThatThrownBy(()->tx(()->reservations.reserve(missing,f.buyer().id(),List.of(new Line(Long.MAX_VALUE,1))))).isInstanceOf(Missing.class);noOrder(missing);
        jdbc.update("UPDATE catalog_sku SET enabled=FALSE WHERE id=?",b);
        long off=order();assertThatThrownBy(()->tx(()->reservations.reserve(off,f.buyer().id(),List.of(new Line(a,1),new Line(b,1))))).isInstanceOf(dev.commerceflow.trade.catalog.CatalogTypes.Conflict.class);noOrder(off);balance(a,2,0);
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?",f.buyer().id());long disabled=order();
        assertThatThrownBy(()->tx(()->reservations.reserve(disabled,f.buyer().id(),List.of(new Line(a,1))))).isInstanceOf(Conflict.class);noOrder(disabled);
        assertThatThrownBy(()->tx(()->reservations.release(order(),"unknown"))).isInstanceOf(Missing.class);
    }
    @Test void databaseBalanceAndUniquenessConstraintsAndLongBoundariesAreEnforced()throws Exception{
        var f=fixture(Long.MAX_VALUE);long sku=f.skus().getFirst(),id=order();
        assertThatThrownBy(()->jdbc.update("UPDATE inventory_stock SET reserved=-1 WHERE sku_id=?",sku)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE inventory_stock SET physical=-1 WHERE sku_id=?",sku)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        jdbc.update("UPDATE inventory_stock SET reserved=? WHERE sku_id=?",Long.MAX_VALUE,sku);long failed=order();
        assertThatThrownBy(()->tx(()->reservations.reserve(failed,f.buyer().id(),List.of(new Line(sku,1))))).isInstanceOf(Conflict.class);noOrder(failed);balance(sku,Long.MAX_VALUE,Long.MAX_VALUE);
        jdbc.update("UPDATE inventory_stock SET reserved=0 WHERE sku_id=?",sku);
        tx(()->reservations.reserve(id,f.buyer().id(),List.of(new Line(sku,1))));balance(sku,Long.MAX_VALUE,1);
        assertThatThrownBy(()->jdbc.update("UPDATE inventory_stock SET physical=0 WHERE sku_id=?",sku)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(()->jdbc.update("INSERT INTO inventory_reservation_line(order_id,sku_id,quantity) VALUES (?,?,1)",id,sku)).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        jdbc.update("UPDATE inventory_stock SET version=? WHERE sku_id=?",Long.MAX_VALUE,sku);long exhausted=order();
        assertThatThrownBy(()->tx(()->reservations.reserve(exhausted,f.buyer().id(),List.of(new Line(sku,1))))).isInstanceOf(Conflict.class);noOrder(exhausted);balance(sku,Long.MAX_VALUE,1);
        jdbc.update("UPDATE inventory_stock SET version=1 WHERE sku_id=?",sku); // Restore the deliberate boundary fault before global reconciliation.
    }
}
