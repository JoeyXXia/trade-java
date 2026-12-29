package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import dev.commerceflow.trade.flashsale.*;
import dev.commerceflow.trade.inventory.InventoryReservationRelay;
import io.lettuce.core.*;
import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpEntity;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "commerceflow.inventory.pilot-enabled=true","commerceflow.inventory.delay-ms=600000",
        "commerceflow.inventory.expiry-delay-ms=600000","commerceflow.flash-sale.delay-ms=600000",
        "commerceflow.flash-sale.recovery-delay-ms=600000","commerceflow.payment.closure-sweep-ms=600000",
        "commerceflow.payment.refund-sweep-ms=600000"})
@ActiveProfiles({"database","payments","inventory-saga","flash-sale-admission","flash-sale-orders","flash-sale-recovery"})
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class FlashSaleRecoveryIT {
    private static final String PASSWORD="fixture-password-123";
    @Container static final MySQLContainer<?> PROVIDER=new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE","mysql"))
            .withDatabaseName("flash_recovery_provider").withUsername("recovery_provider").withPassword(UUID.randomUUID().toString());
    static final Map<String,Supplier<Object>> SETTINGS=new HashMap<>();
    static Process providerProcess;
    static Gate inventoryGate,providerGate;
    static RedisProxy proxy;
    static RedisClient inspector;
    static JdbcTemplate inventory;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry props) throws Exception {
        FlashSaleOrdersIT.INVENTORY.start(); FlashSaleOrdersIT.REDIS.start();
        FlashSaleOrdersIT.properties((key,value)->{ props.add(key,value); SETTINGS.put(key,value); });
        inventory=new JdbcTemplate(new DriverManagerDataSource(FlashSaleOrdersIT.INVENTORY.getJdbcUrl(),
                FlashSaleOrdersIT.INVENTORY.getUsername(),FlashSaleOrdersIT.INVENTORY.getPassword()));
        inventoryGate=new Gate(URI.create((String)SETTINGS.get("commerceflow.inventory.origin").get()));
        setting(props,"commerceflow.inventory.origin",inventoryGate.origin());
        proxy=new RedisProxy(FlashSaleOrdersIT.REDIS.getHost(),FlashSaleOrdersIT.REDIS.getMappedPort(6379));
        setting(props,"commerceflow.admission.host","127.0.0.1"); setting(props,"commerceflow.admission.port",proxy.server.getLocalPort());
        inspector=RedisClient.create(RedisURI.Builder.redis(FlashSaleOrdersIT.REDIS.getHost(),FlashSaleOrdersIT.REDIS.getMappedPort(6379))
                .withPassword(((String)SETTINGS.get("commerceflow.admission.password").get()).toCharArray()).withTimeout(Duration.ofSeconds(3)).build());
        Path module=TestImages.repositoryRoot().resolve("backend/payment-simulator");
        Flyway.configure().dataSource(PROVIDER.getJdbcUrl(),PROVIDER.getUsername(),PROVIDER.getPassword())
                .locations("filesystem:"+module.resolve("src/main/resources/db/provider")).cleanDisabled(true).load().migrate();
        byte[] signing=new byte[64]; new java.security.SecureRandom().nextBytes(signing);
        String key=Base64.getEncoder().encodeToString(signing);
        setting(props,"commerceflow.payment.signing-key-base64",key);
        Path log=module.resolve("target/day39-provider-it.log");
        var builder=javaProcess(module.resolve("target/payment-simulator-0.1.0-SNAPSHOT.jar"),log,
                "--spring.profiles.active=provider","--server.port=0");
        builder.environment().put("PROVIDER_DB_URL",PROVIDER.getJdbcUrl()); builder.environment().put("PROVIDER_DB_USER",PROVIDER.getUsername());
        builder.environment().put("PROVIDER_DB_PASSWORD",PROVIDER.getPassword()); builder.environment().put("PROVIDER_SIGNING_KEY_BASE64",key);
        providerProcess=builder.start();
        providerGate=new Gate(URI.create("http://127.0.0.1:"+awaitPort(providerProcess,log)));
        setting(props,"commerceflow.payment.provider-url",providerGate.origin());
    }
    private static void setting(DynamicPropertyRegistry props,String key,Object value) { props.add(key,()->value); SETTINGS.put(key,()->value); }
    private static ProcessBuilder javaProcess(Path jar,Path log,String... options) {
        String executable=System.getProperty("os.name").startsWith("Windows")?"java.exe":"java";
        var command=new ArrayList<>(List.of(Path.of(System.getProperty("java.home"),"bin",executable).toString(),"-jar",jar.toString()));
        command.addAll(List.of(options)); return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
    }
    private static int awaitPort(Process process,Path log) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
        while(process.isAlive() && System.nanoTime()<end) {
            var match=Pattern.compile("Tomcat started on port (\\d+)").matcher(Files.readString(log));
            if(match.find()) return Integer.parseInt(match.group(1)); Thread.sleep(100);
        }
        throw new IllegalStateException("Fixture JAR did not start; inspect its target log");
    }
    @AfterAll static void close() throws Exception {
        if(proxy!=null) proxy.close(); if(inspector!=null) inspector.shutdown();
        if(providerGate!=null) providerGate.close(); if(inventoryGate!=null) inventoryGate.close();
        if(providerProcess!=null) { providerProcess.destroy(); if(!providerProcess.waitFor(8,TimeUnit.SECONDS)) providerProcess.destroyForcibly(); }
        FlashSaleOrdersIT.close(); FlashSaleOrdersIT.REDIS.stop(); FlashSaleOrdersIT.INVENTORY.stop();
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired FlashSaleRecovery recovery;
    @Autowired FlashSaleRecoveryStore store;
    @Autowired FlashSaleOrderWorker worker;
    @Autowired InventoryReservationRelay relay;
    @Autowired FlashSaleRedis redis;
    @Autowired FlashSaleService sales;
    @Autowired FlashSaleRebuildStore rebuildStore;
    private User admin,buyer,other;
    private long sku;
    record User(long id,String token) {}
    @BeforeEach void fixture() throws Exception {
        inventoryGate.down.set(false); providerGate.down.set(false); proxy.drop.set(null); proxy.holdAttempt=null;
        admin=user("ADMIN"); buyer=user("BUYER"); other=user("BUYER");
        String code=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",code,admin.id(),admin.id());
        long product=jdbc.queryForObject("SELECT id FROM catalog_product WHERE title=?",Long.class,code);
        jdbc.update("INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,?,'fixture',2000,?,?)",product,code,admin.id(),admin.id());
        sku=jdbc.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?",Long.class,code);
        inventory.update("INSERT INTO inventory_stock(sku_id,physical) VALUES (?,5)",sku);
    }

    @Test void recoveryReplaysAnAdmittedIntentAfterSqlCheckpointFailureAndConcurrentScans() throws Exception {
        String activity=activity(1), id=intent(buyer,activity);
        assertThat(expect(checkout(buyer,id),202).path("state").asText()).isEqualTo("PREPARED");
        assertThat(redisRemaining(activity)).isEqualTo("1");
        jdbc.execute("ALTER TABLE flash_sale_order_outbox ADD CONSTRAINT fixture_day39_checkpoint CHECK(attempt_id<>'"+id+"')");
        try { advance(id); assertThat(state(id)).isEqualTo("PREPARED"); assertThat(redisRemaining(activity)).isEqualTo("0"); }
        finally { jdbc.execute("ALTER TABLE flash_sale_order_outbox DROP CHECK fixture_day39_checkpoint"); }
        wake(id); var barrier=new CyclicBarrier(8);
        try(var pool=Executors.newFixedThreadPool(8)) {
            var tasks=new ArrayList<Future<Boolean>>();
            for(int i=0;i<8;i++) tasks.add(pool.submit(()->{ barrier.await(10,TimeUnit.SECONDS); return recovery.runOnce(UUID.fromString(id)); }));
            for(var task:tasks) task.get(20,TimeUnit.SECONDS);
        }
        assertThat(state(id)).isEqualTo("QUEUED"); assertThat(events(id)).isOne();
        consume(id); settleInventory();
        assertThat(result(buyer,id).path("state").asText()).isEqualTo("ORDER_CREATED");
        assertThat(stock()).isOne();
        System.out.println("DAY39 CHECKPOINT preparedBeforeLua=true sqlFailureRetained=true concurrentScans=8 eventCount=1 orders=1 stockEffects=1");
    }

    @Test void aRealTradeProcessKilledAfterLuaCommitRecoversTheSameDurableCheckout() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); expect(checkout(buyer,id),202);
        proxy.holdAttempt=id; proxy.held=new CountDownLatch(1); proxy.release=new CountDownLatch(1);
        Path module=TestImages.repositoryRoot().resolve("backend/trade-service");
        var child=javaProcess(module.resolve("target/trade-service-0.1.0-SNAPSHOT.jar"),module.resolve("target/day39-killed-trade-it.log"),
                "--spring.profiles.active=database,payments,inventory-saga,flash-sale-admission,flash-sale-orders,flash-sale-recovery","--server.port=0",
                "--commerceflow.flash-sale.delay-ms=600000","--commerceflow.flash-sale.recovery-delay-ms=500",
                "--commerceflow.inventory.delay-ms=600000","--commerceflow.inventory.expiry-delay-ms=600000",
                "--commerceflow.payment.closure-sweep-ms=600000","--commerceflow.payment.refund-sweep-ms=600000");
        var env=child.environment();
        env.put("TRADE_DB_URL",OutboxRelayIT.db.mysql.getJdbcUrl()); env.put("TRADE_DB_USER",OutboxRelayIT.db.mysql.getUsername());
        env.put("TRADE_DB_PASSWORD",OutboxRelayIT.db.mysql.getPassword());
        env.put("JWT_SECRET_BASE64",value("commerceflow.jwt-secret-base64"));
        env.put("INVENTORY_RESERVATION_PILOT","true"); env.put("INVENTORY_ORIGIN",value("commerceflow.inventory.origin"));
        env.put("INVENTORY_COMMAND_TOKEN",value("commerceflow.inventory.command-token"));
        env.put("REDIS_HOST","127.0.0.1"); env.put("REDIS_PORT",value("commerceflow.admission.port")); env.put("REDIS_PASSWORD",value("commerceflow.admission.password"));
        env.put("PAYMENT_PROVIDER_URL",value("commerceflow.payment.provider-url")); env.put("PAYMENT_PROVIDER_SIGNING_KEY_BASE64",value("commerceflow.payment.signing-key-base64"));
        env.put("MQ_NAMESRV_ADDR",value("commerceflow.flash-sale.nameserver")); env.put("FLASH_SALE_TOPIC",value("commerceflow.flash-sale.topic"));
        env.put("FLASH_SALE_PRODUCER_GROUP","Day39ChildPublisher"); env.put("FLASH_SALE_CONSUMER_GROUP",value("commerceflow.flash-sale.consumer-group"));
        env.put("FLASH_SALE_BROKER",value("commerceflow.flash-sale.broker"));
        Process process=child.start();
        try {
            assertThat(proxy.held.await(60,TimeUnit.SECONDS)).as("Child must execute a real ADMIT before kill").isTrue();
            process.destroyForcibly(); assertThat(process.waitFor(10,TimeUnit.SECONDS)).isTrue();
        } finally { process.destroyForcibly(); proxy.release.countDown(); proxy.holdAttempt=null; }
        assertThat(state(id)).isEqualTo("PREPARED"); assertThat(events(id)).isZero(); assertThat(redisRemaining(activity)).isEqualTo("0");
        // Simulate passage of the persisted lease deadline; production waits for actual DB expiry.
        jdbc.update("UPDATE purchase_attempt SET recovery_until=TIMESTAMPADD(SECOND,-1,NOW(6)),recovery_next_at=NOW(6) WHERE id=?",id);
        recovery.runOnce(UUID.fromString(id)); assertThat(events(id)).isOne(); consume(id); settleInventory();
        assertThat(result(buyer,id).path("state").asText()).isEqualTo("ORDER_CREATED");
        assertThat(stock()).isOne();
        System.out.println("DAY39 PROCESS actualTradeJarKilled=true redisCommitted=true sqlCheckpointAbsent=true originalAttemptRecovered=true eventCount=1 stockEffects=1");
    }

    @Test void expiredLegacyAdmissionReturnsOnceAndOldCallsCannotStealANewQualification() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); admit(buyer,id); expireIntent(id); advance(id);
        assertThat(state(id)).isEqualTo("RELEASED"); assertThat(redisRemaining(activity)).isEqualTo("1"); assertThat(events(id)).isZero();
        String next=intent(buyer,activity); assertThat(next).isNotEqualTo(id); admit(buyer,next);
        var model=sales.activity(Long.parseLong(activity));
        assertThat(redis.execute("RELEASE",model,id,Long.toString(buyer.id())).decision()).isEqualTo("RETURNED");
        assertThat(redis.execute("ADMIT",model,id,Long.toString(buyer.id())).decision()).isEqualTo("RETURNED");
        assertThat(redis.execute("LOOKUP",model,next,Long.toString(buyer.id())).decision()).isEqualTo("ADMITTED");
        assertThat(redisRemaining(activity)).isEqualTo("0");
        System.out.println("DAY39 LEGACY noInventedShipping=true expiredReturnedOnce=true newAttempt=true oldRetryDidNotClearNewBuyerBinding=true");
    }

    @Test void aLostReleaseReplyKeepsSqlQualificationUntilTheOriginalReturnIsConfirmed() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); admit(buyer,id); expireIntent(id); proxy.drop.set("RELEASE"); advance(id);
        assertThat(proxy.drop.get()).isNull(); assertThat(state(id)).isEqualTo("RELEASING"); assertThat(held(id)).isTrue();
        assertThat(redisRemaining(activity)).isEqualTo("1"); assertThat(intent(buyer,activity)).isEqualTo(id);
        advance(id); assertThat(state(id)).isEqualTo("RELEASED"); assertThat(held(id)).isFalse(); assertThat(redisRemaining(activity)).isEqualTo("1");
        System.out.println("DAY39 RELEASE_REPLY_LOSS redisReturned=true sqlHeldUntilConfirmation=true duplicateReturnCredit=0");
    }

    @Test void sqlFinalizationFailureDoesNotDoubleReturnTheTokenOrDatabaseAllocation() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); expect(checkout(buyer,id),202); advance(id); consume(id);
        inventory.update("UPDATE inventory_stock SET physical=0 WHERE sku_id=?",sku); settleInventory();
        assertThat(result(buyer,id).path("orderState").asText()).isEqualTo("RESERVATION_FAILED");
        advance(id); assertThat(redisRemaining(activity)).isEqualTo("0"); settleInventory();
        jdbc.execute("ALTER TABLE purchase_attempt ADD CONSTRAINT fixture_day39_finish CHECK(id<>'"+id+"' OR state<>'RELEASED')");
        try {
            advance(id); assertThat(state(id)).isEqualTo("RELEASING"); assertThat(held(id)).isTrue();
            assertThat(allocated(activity)).isOne(); assertThat(redisRemaining(activity)).isEqualTo("1");
        } finally { jdbc.execute("ALTER TABLE purchase_attempt DROP CHECK fixture_day39_finish"); }
        advance(id); assertThat(state(id)).isEqualTo("RELEASED"); assertThat(allocated(activity)).isZero();
        assertThat(redisRemaining(activity)).isEqualTo("1"); assertThat(stock()).isZero();
        System.out.println("DAY39 FINALIZE sqlFailureAfterRedisReturn=true tokenCredits=1 databaseReturns=1 qualifiedOnlyAfterCommit=true");
    }

    @Test void providerAndInventoryUnknownsDoNotReleaseUntilBothClosingAndReleaseAreConfirmed() throws Exception {
        String activity=activity(1), id=ordered(activity); long order=order(id);
        jdbc.update("UPDATE trade_order SET created_at=TIMESTAMPADD(MINUTE,-16,NOW(6)) WHERE id=?",order);
        providerGate.down.set(true); advance(id);
        assertThat(result(buyer,id).path("orderState").asText()).isEqualTo("CLOSING"); assertThat(stock()).isOne();
        assertThat(held(id)).isTrue(); assertThat(allocated(activity)).isOne(); assertThat(redisRemaining(activity)).isEqualTo("0");
        providerGate.down.set(false); advance(id); inventoryGate.down.set(true); relay.dispatchOne(); advance(id);
        assertThat(held(id)).isTrue(); assertThat(stock()).isOne(); assertThat(redisRemaining(activity)).isEqualTo("0");
        inventoryGate.down.set(false); settleInventory(); advance(id);
        assertThat(state(id)).isEqualTo("RELEASED"); assertThat(stock()).isZero(); assertThat(allocated(activity)).isZero(); assertThat(redisRemaining(activity)).isEqualTo("1");
        assertThat(intent(buyer,activity)).isNotEqualTo(id);
        System.out.println("DAY39 CLOSE provider503Held=true inventory503Held=true providerClosedAndReleaseReceiptRequired=true finalQuota=0 finalStock=0 tokenCredits=1");
    }

    @Test void aPaidOrderRemainsACompletedPurchaseAndNeverReturnsItsQualification() throws Exception {
        String activity=activity(1), id=ordered(activity);
        expect(call(buyer,HttpMethod.POST,"/api/orders/"+order(id)+"/payment",null),200); advance(id);
        assertThat(result(buyer,id).path("orderState").asText()).isEqualTo("PAID"); assertThat(held(id)).isTrue();
        assertThat(allocated(activity)).isOne(); assertThat(redisRemaining(activity)).isEqualTo("0"); assertThat(stock()).isOne();
        assertThat(jdbc.queryForObject("SELECT recovery_next_at IS NULL FROM purchase_attempt WHERE id=?",Boolean.class,id)).isTrue();
        System.out.println("DAY39 PAID actualProviderPaid=true noTokenReturn=true noQualificationReturn=true successLeavesRecoveryQueue=true");
    }

    @Test void cancellationTombstoneFencesTheStillPendingOriginalReserve() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); expect(checkout(buyer,id),202); advance(id); consume(id);
        long order=order(id);
        jdbc.update("UPDATE trade_order SET created_at=TIMESTAMPADD(MINUTE,-16,NOW(6)) WHERE id=?",order); advance(id);
        jdbc.update("UPDATE inventory_saga_outbox SET next_attempt_at=TIMESTAMPADD(HOUR,1,NOW(6)) WHERE order_id=? AND purpose='RESERVE'",order);
        relay.dispatchOne(); assertThat(result(buyer,id).path("orderState").asText()).isEqualTo("CLOSED"); advance(id);
        assertThat(state(id)).isEqualTo("RELEASED"); settleInventory();
        assertThat(jdbc.queryForObject("SELECT status FROM inventory_saga_outbox WHERE order_id=? AND purpose='RESERVE'",String.class,order)).isEqualTo("REJECTED");
        assertThat(stock()).isZero(); assertThat(allocated(activity)).isZero(); assertThat(redisRemaining(activity)).isEqualTo("1");
        System.out.println("DAY39 LATE_RESERVE cancelReceiptBeforeReturn=true delayedReserveRejected=true releasedOrderNotRevived=true");
    }

    @Test void aLateRealMqDeliveryCannotResurrectAnExpiredQueuedIntent() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); expect(checkout(buyer,id),202); advance(id);
        assertThat(state(id)).isEqualTo("QUEUED"); expireIntent(id); advance(id); assertThat(state(id)).isEqualTo("RELEASED");
        consume(id); assertThat(orderCount(buyer)).isZero(); assertThat(allocated(activity)).isZero(); assertThat(stock()).isZero();
        assertThat(redisRemaining(activity)).isEqualTo("1");
        System.out.println("DAY39 LATE_MQ realBrokerDeliveryAfterSeal=true inboxAcknowledged=true orders=0 tokenCredits=1");
    }

    @Test void expiredRecoveryLeaseCannotCheckpointOrFinalizeOverANewOwner() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); expect(checkout(buyer,id),202);
        var old=store.claim(UUID.fromString(id)); assertThat(old).isNotNull();
        jdbc.update("UPDATE purchase_attempt SET recovery_until=TIMESTAMPADD(SECOND,-1,NOW(6)),recovery_next_at=NOW(6) WHERE id=?",id);
        var current=store.claim(UUID.fromString(id)); assertThat(current).isNotNull(); assertThat(current.token()).isNotEqualTo(old.token());
        assertThat(store.checkpoint(old)).isFalse(); assertThat(store.finish(old,"RETURNED")).isFalse();
        assertThat(redis.execute("ADMIT",sales.activity(Long.parseLong(activity)),id,Long.toString(buyer.id())).decision()).isEqualTo("ADMITTED");
        assertThat(store.checkpoint(current)).isTrue(); assertThat(events(id)).isOne(); consume(id); settleInventory();
        System.out.println("DAY39 FENCING expiredOwnerCheckpoint=false expiredOwnerFinalize=false currentOwnerEventCount=1");
    }

    @Test void missingRedisLedgerRemainsAnObservableRetryInsteadOfMintingARefund() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); admit(buyer,id); expireIntent(id);
        try(var c=inspector.connect()) { c.sync().del(control(activity),ledger(activity)); }
        advance(id); assertThat(state(id)).isEqualTo("RELEASING"); assertThat(held(id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT recovery_error FROM purchase_attempt WHERE id=?",String.class,id)).isEqualTo("REDIS_RELEASE_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT recovery_next_at>NOW(6) FROM purchase_attempt WHERE id=?",Boolean.class,id)).isTrue();
        try(var c=inspector.connect()) { assertThat(c.sync().exists(control(activity),ledger(activity))).isZero(); }
        System.out.println("DAY39 MISSING_LEDGER noBlindCredit=true sqlQualificationHeld=true persistentRetryAndError=true rebuildDeferredToDay40=true");
    }

    @Test void checkoutProtectsOwnershipAndCancellationBeforeAdmissionNeverCreditsAToken() throws Exception {
        String activity=activity(1), id=intent(buyer,activity);
        expect(checkout(null,id),401); expect(checkout(admin,id),403); expect(checkout(other,id),404);
        assertThat(state(id)).isEqualTo("PENDING_ADMISSION");
        expect(checkout(buyer,id),202); expect(checkout(buyer,id),202);
        expect(call(buyer,HttpMethod.POST,"/api/flash-sale-attempts/"+id+"/checkout",Map.of("receiver","changed","address","fixture")),409);
        assertThat(events(id)).isZero(); assertThat(redisRemaining(activity)).isEqualTo("1");
        expireIntent(id); advance(id);
        assertThat(state(id)).isEqualTo("RELEASED"); assertThat(held(id)).isFalse();
        assertThat(jdbc.queryForObject("SELECT release_decision FROM purchase_attempt WHERE id=?",String.class,id)).isEqualTo("CANCELED");
        assertThatThrownBy(()->jdbc.update("UPDATE purchase_attempt SET release_decision=NULL WHERE id=?",id))
                .hasMessageContaining("ck_attempt_workflow");
        assertThatThrownBy(()->jdbc.update("UPDATE purchase_attempt SET qualification_held=TRUE WHERE id=?",id))
                .hasMessageContaining("ck_attempt_workflow");
        var model=sales.activity(Long.parseLong(activity));
        assertThat(redis.execute("ADMIT",model,id,Long.toString(buyer.id())).decision()).isEqualTo("CANCELED");
        assertThat(redis.execute("RELEASE",model,id,Long.toString(buyer.id())).decision()).isEqualTo("CANCELED");
        assertThat(redisRemaining(activity)).isEqualTo("1"); assertThat(events(id)).isZero();
        assertThat(intent(buyer,activity)).isNotEqualTo(id);
        System.out.println("DAY39 CANCELED checkout401403404=true immutableShipping=true canceledBeforeAdmission=true credits=0 lateAdmitSealed=true sqlNullReceiptRejected=true");
    }

    @Test void rebuildAfterActualRedisFlushPreservesPaidAllocationAndFencesOldMqAndCommands() throws Exception {
        String activity=activity(2), paid=ordered(activity);
        expect(call(buyer,HttpMethod.POST,"/api/orders/"+order(paid)+"/payment",null),200);
        assertThat(jdbc.queryForObject("SELECT recovery_next_at IS NOT NULL FROM purchase_attempt WHERE id=?",Boolean.class,paid)).isTrue();
        String queued=intent(other,activity); expect(checkout(other,queued),202); advance(queued);
        var old=sales.activity(Long.parseLong(activity));
        try(var c=inspector.connect()) { c.sync().flushdb(); }
        pause(activity);
        assertThat(expect(rebuild(activity),200).path("remaining").asInt()).isOne();
        assertThat(allocated(activity)).isOne(); assertThat(held(paid)).isTrue();
        assertThat(jdbc.queryForObject("SELECT recovery_next_at IS NULL AND recovery_token IS NULL FROM purchase_attempt WHERE id=?",Boolean.class,paid)).isTrue();
        assertThat(state(queued)).isEqualTo("RELEASED"); assertThat(held(queued)).isFalse();
        assertThat(jdbc.queryForObject("SELECT release_decision FROM purchase_attempt WHERE id=?",String.class,queued)).isEqualTo("EPOCH_RETIRED");
        assertThat(redis.execute("ADMIT",old,queued,Long.toString(other.id())).decision()).isEqualTo("EPOCH_CHANGED");
        assertThat(redis.execute("RELEASE",old,queued,Long.toString(other.id())).decision()).isEqualTo("EPOCH_CHANGED");
        assertThat(redis.execute("INIT",old,"","").decision()).isEqualTo("UNAVAILABLE");
        consume(queued); assertThat(orderCount(other)).isZero(); assertThat(stock()).isOne();
        String fresh=intent(other,activity); admit(other,fresh); assertThat(redisRemaining(activity)).isEqualTo("0");
        expect(rebuild(activity),200); assertThat(redisRemaining(activity)).isEqualTo("0");
        expect(call(buyer,HttpMethod.POST,"/api/flash-sales/"+activity+"/attempts",null),409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_rebuild_audit WHERE activity_id=? AND completed_at IS NOT NULL",Integer.class,activity)).isOne();
        System.out.println("DAY40 FLUSH realFlushDb=true paidAllocation=1 rebuiltRemaining=1 paidRecoveryQueueCleared=true oldMqOrders=0 oldAdmitReleaseInitFenced=true repeatDoesNotRefill=true");
    }

    @Test void unresolvedOrderAndUnknownInventoryKeepRebuildPausedUntilOriginalReleaseReceipt() throws Exception {
        String activity=activity(1), id=ordered(activity);
        try(var c=inspector.connect()) { c.sync().del(control(activity),ledger(activity)); }
        pause(activity); expect(rebuild(activity),409); assertThat(phase(activity)).isEqualTo("PAUSED");
        assertThat(held(id)).isTrue(); assertThat(allocated(activity)).isOne();
        jdbc.update("UPDATE trade_order SET created_at=TIMESTAMPADD(MINUTE,-16,NOW(6)) WHERE id=?",order(id));
        providerGate.down.set(true);
        try { advance(id); expect(rebuild(activity),409); assertThat(phase(activity)).isEqualTo("PAUSED"); }
        finally { providerGate.down.set(false); }
        advance(id); inventoryGate.down.set(true);
        try { relay.dispatchOne(); expect(rebuild(activity),409); assertThat(stock()).isOne(); }
        finally { inventoryGate.down.set(false); }
        settleInventory(); advance(id);
        assertThat(state(id)).isEqualTo("RELEASING"); assertThat(held(id)).isTrue();
        expect(rebuild(activity),200); assertThat(state(id)).isEqualTo("RELEASED");
        assertThat(allocated(activity)).isZero(); assertThat(redisRemaining(activity)).isEqualTo("1"); assertThat(stock()).isZero();
        System.out.println("DAY40 UNSETTLED provider503Paused=true inventory503Paused=true originalCloseAndReleaseRequired=true confirmedFinalRemaining=1");
    }

    @Test void lostInstallReplyCanOnlyQueryTheOriginalPlanAndNeverReinstall() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); admit(buyer,id);
        pause(activity); proxy.drop.set("INSTALL");
        expect(rebuild(activity),503); assertThat(proxy.drop.get()).isNull();
        assertThat(phase(activity)).isEqualTo("INSTALLING"); assertThat(held(id)).isTrue();
        String target=jdbc.queryForObject("SELECT rebuild_epoch FROM flash_sale_activity WHERE id=?",String.class,activity);
        try(var c=inspector.connect()) { assertThat(c.sync().hget(control(activity),"gate")).isEqualTo("PAUSED"); }
        assertThat(expect(rebuild(activity),200).path("epoch").asText()).isEqualTo(target);
        assertThat(state(id)).isEqualTo("RELEASED"); assertThat(redisRemaining(activity)).isEqualTo("1");
        String fresh=intent(buyer,activity); admit(buyer,fresh);
        expect(rebuild(activity),200); assertThat(redisRemaining(activity)).isEqualTo("0");
        System.out.println("DAY40 LOST_INSTALL actualRedisCommitReplyLost=true samePlanChecked=true noSecondInstall=true repeatAfterDebitKeepsZero=true");
    }

    @Test void sqlCommitFailureAfterRedisInstallRetainsPauseAndResumesWithoutRefilling() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); expect(checkout(buyer,id),202); advance(id);
        pause(activity);
        jdbc.execute("ALTER TABLE purchase_attempt ADD CONSTRAINT fixture_day40_install CHECK(id<>'"+id+"' OR state<>'RELEASED')");
        try { expect(rebuild(activity),503); assertThat(phase(activity)).isEqualTo("INSTALLING"); assertThat(held(id)).isTrue(); }
        finally { jdbc.execute("ALTER TABLE purchase_attempt DROP CHECK fixture_day40_install"); }
        expect(rebuild(activity),200); assertThat(state(id)).isEqualTo("RELEASED");
        assertThat(redisRemaining(activity)).isEqualTo("1"); consume(id); assertThat(orderCount(buyer)).isZero();
        System.out.println("DAY40 SQL_FAIL redisInstalledBeforeSql=true sqlPauseRetained=true retryOriginalSnapshot=true lateRealMqSealed=true");
    }

    @Test void aMissingInstalledLedgerIsNeverAutomaticallyReinitialized() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); pause(activity);
        proxy.drop.set("INSTALL"); expect(rebuild(activity),503);
        String target=jdbc.queryForObject("SELECT rebuild_epoch FROM flash_sale_activity WHERE id=?",String.class,activity);
        try(var c=inspector.connect()) { c.sync().del(control(activity),"cf:flash:{"+activity+"}:"+target+":admission"); }
        expect(rebuild(activity),503); expect(rebuild(activity),503);
        assertThat(phase(activity)).isEqualTo("INSTALLING"); assertThat(held(id)).isTrue();
        try(var c=inspector.connect()) { assertThat(c.sync().exists(control(activity),"cf:flash:{"+activity+"}:"+target+":admission")).isZero(); }
        System.out.println("DAY40 SECOND_LOSS noInitReplay=true missingCheckpointRemainsPaused=true offlineRecoveryRequired=true");
    }

    @Test void pauseRejectsNewCheckpointsAndInvalidatesOldRecoveryOwners() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); expect(checkout(buyer,id),202);
        var claim=store.claim(UUID.fromString(id)); assertThat(claim).isNotNull();
        pause(activity);
        expect(call(other,HttpMethod.POST,"/api/flash-sales/"+activity+"/attempts",null),409);
        expect(call(buyer,HttpMethod.POST,"/api/flash-sale-attempts/"+id+"/admission",null),409);
        expect(checkout(buyer,id),409);
        assertThatThrownBy(()->store.checkpoint(claim)).isInstanceOfSatisfying(
                dev.commerceflow.trade.catalog.CatalogTypes.Conflict.class,e->assertThat(e.code).isEqualTo("FLASH_SALE_PAUSED"));
        assertThat(events(id)).isZero(); expect(rebuild(activity),200);
        assertThat(store.checkpoint(claim)).isFalse(); assertThat(store.finish(claim,"RETURNED")).isFalse();
        assertThat(state(id)).isEqualTo("RELEASED");
        assertThatThrownBy(()->jdbc.update("UPDATE purchase_attempt SET retired_by_epoch=NULL WHERE id=?",id)).hasMessageContaining("ck_attempt_retirement");
        System.out.println("DAY40 PAUSE newAttemptAdmissionCheckoutBlocked=true oldCheckpointNoEvent=true oldLeaseInvalidated=true retirementReceiptConstraint=true");
    }

    @Test void rebuildRequiresAdminPauseAndConsistentSqlAllocation() throws Exception {
        String activity=activity(1); String path="/api/admin/flash-sales/"+activity+"/admission-rebuild";
        expect(call(null,HttpMethod.POST,path+"/pause",null),401); expect(call(buyer,HttpMethod.POST,path+"/pause",null),403);
        expect(call(null,HttpMethod.POST,path,null),401); expect(call(buyer,HttpMethod.POST,path,null),403);
        expect(rebuild(activity),409); pause(activity);
        jdbc.update("UPDATE flash_sale_activity SET allocated_quantity=1 WHERE id=?",activity);
        expect(rebuild(activity),409); assertThat(phase(activity)).isEqualTo("PAUSED");
        jdbc.update("UPDATE flash_sale_activity SET allocated_quantity=0 WHERE id=?",activity);
        expect(rebuild(activity),200);
        System.out.println("DAY40 GUARDS admin401403=true explicitPauseRequired=true allocationMismatchPaused=true");
    }

    @Test void lostOpenReplyLeavesSqlPausedUntilTheSameInstalledEpochIsConfirmed() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); pause(activity); proxy.drop.set("OPEN");
        expect(rebuild(activity),503); assertThat(proxy.drop.get()).isNull();
        assertThat(phase(activity)).isEqualTo("INSTALLED"); assertThat(state(id)).isEqualTo("RELEASED");
        expect(call(other,HttpMethod.POST,"/api/flash-sales/"+activity+"/attempts",null),409);
        expect(rebuild(activity),200); assertThat(phase(activity)).isEqualTo("OPEN");
        assertThat(redisRemaining(activity)).isEqualTo("1");
        System.out.println("DAY40 LOST_OPEN redisOpenReplyLost=true sqlStillPaused=true originalEpochResume=true");
    }

    @Test void concurrentRebuildersDispatchOnlyOneInstallForTheDurableSnapshot() throws Exception {
        String activity=activity(1), id=intent(buyer,activity); pause(activity);
        int before=proxy.installs.get(); var barrier=new CyclicBarrier(4);
        try(var pool=Executors.newFixedThreadPool(4)) {
            var tasks=new ArrayList<Future<Integer>>();
            for(int i=0;i<4;i++) tasks.add(pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return rebuild(activity).getStatusCode().value();}));
            for(var task:tasks) assertThat(task.get(20,TimeUnit.SECONDS)).isIn(200,503);
        }
        expect(rebuild(activity),200); assertThat(proxy.installs.get()-before).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_rebuild_audit WHERE activity_id=?",Integer.class,activity)).isOne();
        assertThat(state(id)).isEqualTo("RELEASED"); assertThat(redisRemaining(activity)).isEqualTo("1");
        System.out.println("DAY40 CONCURRENT rebuilders=4 durablePlans=1 installDispatches=1 terminalRetirements=1");
    }

    private String phase(String activity) { return jdbc.queryForObject("SELECT admission_phase FROM flash_sale_activity WHERE id=?",String.class,activity); }
    private void pause(String activity) throws Exception { expect(call(admin,HttpMethod.POST,"/api/admin/flash-sales/"+activity+"/admission-rebuild/pause",null),200); }
    private ResponseEntity<String> rebuild(String activity) { return call(admin,HttpMethod.POST,"/api/admin/flash-sales/"+activity+"/admission-rebuild",null); }

    private static String value(String key) { return String.valueOf(SETTINGS.get(key).get()); }
    private String activity(int total) throws Exception {
        String id=expect(call(admin,HttpMethod.POST,"/api/admin/flash-sales",Map.of("title","fixture","skuId",Long.toString(sku),"salePriceCents","1200",
                "totalQuantity",total,"startsAt",Instant.now().minusSeconds(60).toString(),"endsAt",Instant.now().plusSeconds(3600).toString())),201).path("id").asText();
        expect(call(admin,HttpMethod.POST,"/api/admin/flash-sales/"+id+"/admission-initialization",null),200); return id;
    }
    private String intent(User user,String activity) throws Exception { return expect(call(user,HttpMethod.POST,"/api/flash-sales/"+activity+"/attempts",null),202).path("id").asText(); }
    private void admit(User user,String id) throws Exception { assertThat(expect(call(user,HttpMethod.POST,"/api/flash-sale-attempts/"+id+"/admission",null),202).path("decision").asText()).isEqualTo("ADMITTED"); }
    private ResponseEntity<String> checkout(User user,String id) { return call(user,HttpMethod.POST,"/api/flash-sale-attempts/"+id+"/checkout",Map.of("receiver","fixture","address","fixture")); }
    private JsonNode result(User user,String id) throws Exception { return expect(call(user,HttpMethod.GET,"/api/flash-sale-attempts/"+id+"/result",null),200); }
    private String state(String id) { return jdbc.queryForObject("SELECT state FROM purchase_attempt WHERE id=?",String.class,id); }
    private boolean held(String id) { return jdbc.queryForObject("SELECT qualification_held FROM purchase_attempt WHERE id=?",Boolean.class,id); }
    private int events(String id) { return jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_order_outbox WHERE attempt_id=?",Integer.class,id); }
    private int allocated(String activity) { return jdbc.queryForObject("SELECT allocated_quantity FROM flash_sale_activity WHERE id=?",Integer.class,activity); }
    private long order(String id) { return jdbc.queryForObject("SELECT order_id FROM purchase_attempt WHERE id=?",Long.class,id); }
    private long orderCount(User user) { return jdbc.queryForObject("SELECT COUNT(*) FROM trade_order WHERE buyer_id=?",Long.class,user.id()); }
    private long stock() { return inventory.queryForObject("SELECT reserved FROM inventory_stock WHERE sku_id=?",Long.class,sku); }
    private void expireIntent(String id) { jdbc.update("UPDATE purchase_attempt SET created_at=TIMESTAMPADD(MINUTE,-16,NOW(6)) WHERE id=?",id); }
    private void wake(String id) { jdbc.update("UPDATE purchase_attempt SET recovery_next_at=NOW(6) WHERE id=? AND qualification_held=TRUE",id); }
    private void advance(String id) { wake(id); recovery.runOnce(UUID.fromString(id)); }
    private String ordered(String activity) throws Exception { String id=intent(buyer,activity); expect(checkout(buyer,id),202); advance(id); consume(id); settleInventory(); return id; }
    private String control(String activity) { return "cf:flash:{"+activity+"}:control"; }
    private String ledger(String activity) { return "cf:flash:{"+activity+"}:"+jdbc.queryForObject("SELECT epoch FROM flash_sale_activity WHERE id=?",String.class,activity)+":admission"; }
    private String redisRemaining(String activity) { try(var c=inspector.connect()) { return c.sync().hget(ledger(activity),"remaining"); } }
    private void consume(String id) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(System.nanoTime()<end) { worker.runOnce(); if(jdbc.queryForObject("SELECT COUNT(*) FROM flash_sale_order_inbox WHERE attempt_id=?",Integer.class,id)==1) return; Thread.sleep(50); }
        fail("Actual MQ delivery did not complete");
    }
    private void settleInventory() {
        for(int i=0;i<30 && jdbc.queryForObject("SELECT COUNT(*) FROM inventory_saga_outbox WHERE status='PENDING'",Integer.class)>0;i++) {
            jdbc.update("UPDATE inventory_saga_outbox SET next_attempt_at=NOW(6) WHERE status='PENDING'"); relay.dispatchOne();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_saga_outbox WHERE status='PENDING'",Integer.class)).isZero();
    }
    private ResponseEntity<String> call(User user,HttpMethod method,String path,Object body) {
        var headers=new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON); if(user!=null) headers.setBearerAuth(user.token());
        return http.exchange(path,method,new HttpEntity<>(body,headers),String.class);
    }
    private JsonNode expect(ResponseEntity<String> response,int status) throws Exception {
        var body=json.readTree(response.getBody()); assertThat(response.getStatusCode().value()).as("HTTP %s",body.path("code").asText()).isEqualTo(status); return body;
    }
    private User user(String role) throws Exception {
        String login="day39"+UUID.randomUUID().toString().replace("-","");
        jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES (?,?,?)",login,passwords.encode(PASSWORD),role);
        long id=jdbc.queryForObject("SELECT id FROM app_user WHERE login_name=?",Long.class,login);
        return new User(id,expect(http.postForEntity("/api/auth/login",Map.of("loginName",login,"password",PASSWORD),String.class),200).path("accessToken").asText());
    }

    static class Gate implements AutoCloseable {
        final AtomicBoolean down=new AtomicBoolean(); final HttpServer server;
        Gate(URI target) throws IOException {
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            server.createContext("/",exchange->{
                try(exchange) {
                    if(down.get()) { exchange.sendResponseHeaders(503,-1); return; }
                    var request=HttpRequest.newBuilder(target.resolve(exchange.getRequestURI())).timeout(Duration.ofSeconds(5));
                    for(String header:List.of("Content-Type","Authorization","X-Trace-Id","X-Provider-Timestamp","X-Provider-Nonce","X-Provider-Signature")) {
                        String value=exchange.getRequestHeaders().getFirst(header); if(value!=null) request.header(header,value);
                    }
                    request.method(exchange.getRequestMethod(),HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
                    var response=client.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
                    exchange.sendResponseHeaders(response.statusCode(),response.body().length); exchange.getResponseBody().write(response.body());
                } catch(InterruptedException stopped) { Thread.currentThread().interrupt(); }
            }); server.start();
        }
        String origin() { return "http://127.0.0.1:"+server.getAddress().getPort(); }
        public void close() { server.stop(0); }
    }

    static class RedisProxy implements AutoCloseable {
        final ServerSocket server=new ServerSocket(0,50,InetAddress.getLoopbackAddress());
        final ExecutorService threads=Executors.newVirtualThreadPerTaskExecutor();
        final AtomicReference<String> drop=new AtomicReference<>();
        final AtomicInteger installs=new AtomicInteger();
        volatile String holdAttempt; volatile CountDownLatch held=new CountDownLatch(1),release=new CountDownLatch(1);
        RedisProxy(String host,int port) throws IOException {
            threads.submit(()->{
                while(!server.isClosed()) try { Socket socket=server.accept(); threads.submit(()->relay(socket,host,port)); } catch(IOException closed) { break; }
            });
        }
        private void relay(Socket client,String host,int port) {
            try(client; Socket upstream=new Socket(host,port)) {
                client.setSoTimeout(10000); upstream.setSoTimeout(10000);
                while(true) {
                    byte[] request=frame(client.getInputStream()); upstream.getOutputStream().write(request); upstream.getOutputStream().flush();
                    byte[] response=frame(upstream.getInputStream()); String command=new String(request,StandardCharsets.UTF_8);
                    if(command.contains("\r\nEVAL\r\n")) {
                        if(command.contains("\r\nINSTALL\r\n")) installs.incrementAndGet();
                        String id=holdAttempt;
                        if(id!=null && command.contains("\r\nADMIT\r\n") && command.contains("\r\n"+id+"\r\n")) {
                            held.countDown(); release.await(30,TimeUnit.SECONDS); return;
                        }
                        String op=drop.get(); if(op!=null && command.contains("\r\n"+op+"\r\n") && drop.compareAndSet(op,null)) return;
                    }
                    client.getOutputStream().write(response); client.getOutputStream().flush();
                }
            } catch(IOException disconnected) { /* Real dropped replies and normal EOF. */ }
            catch(InterruptedException stopped) { Thread.currentThread().interrupt(); }
        }
        private static byte[] frame(InputStream input) throws IOException {
            int type=input.read(); if(type<0) throw new EOFException(); var output=new ByteArrayOutputStream(); output.write(type);
            var header=new ByteArrayOutputStream(); int next;
            while((next=input.read())>=0) { output.write(next); if(next=='\n') break; header.write(next); }
            if(next<0) throw new EOFException(); String value=header.toString(StandardCharsets.US_ASCII).strip();
            if(type=='$') { int size=Integer.parseInt(value); if(size>=0) { byte[] body=input.readNBytes(size+2); if(body.length!=size+2) throw new EOFException(); output.write(body); } }
            else if(type=='*') { for(int i=0,count=Integer.parseInt(value);i<count;i++) output.write(frame(input)); }
            else if(type!='+' && type!='-' && type!=':') throw new IOException("Unexpected RESP2 frame");
            return output.toByteArray();
        }
        public void close() throws IOException { release.countDown(); server.close(); threads.shutdownNow(); }
    }
}
