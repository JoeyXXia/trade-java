package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.flashsale.*;
import io.lettuce.core.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

import static org.assertj.core.api.Assertions.*;

// This suite isolates the existing 12-caller Lua/replay contract; the bounded entrance is measured separately.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties="commerceflow.admission.max-concurrent-writes=16")
@ActiveProfiles({"database", "flash-sale-admission"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class FlashSaleAdmissionIT {
    private static final String PASSWORD = "fixture-password-123";
    private static final String REDIS_PASSWORD = UUID.randomUUID().toString();
    private static final byte[] SECRET = new byte[64];
    static { new java.security.SecureRandom().nextBytes(SECRET); }
    @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("admission").withUsername("admission_test").withPassword(UUID.randomUUID().toString());
    @Container static final GenericContainer<?> REDIS = new GenericContainer<>(TestImages.locked("REDIS_IMAGE", "redis"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", REDIS_PASSWORD);
    private static ReplyLossProxy proxy;
    private static RedisClient inspector;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry props) throws IOException {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        props.add("spring.datasource.url", MYSQL::getJdbcUrl);
        props.add("spring.datasource.username", MYSQL::getUsername);
        props.add("spring.datasource.password", MYSQL::getPassword);
        props.add("commerceflow.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(SECRET));
        proxy = new ReplyLossProxy(REDIS.getHost(), REDIS.getMappedPort(6379));
        props.add("commerceflow.admission.host", () -> "127.0.0.1");
        props.add("commerceflow.admission.port", () -> proxy.server.getLocalPort());
        props.add("commerceflow.admission.password", () -> REDIS_PASSWORD);
        inspector = RedisClient.create(RedisURI.Builder.redis(REDIS.getHost(), REDIS.getMappedPort(6379))
                .withPassword(REDIS_PASSWORD.toCharArray()).withTimeout(Duration.ofSeconds(3)).build());
    }

    @AfterAll static void close() throws IOException {
        if (proxy != null) proxy.close();
        if (inspector != null) inspector.shutdown();
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired FlashSaleRedis redis;
    @Autowired PlatformTransactionManager transactions;
    private User admin, buyer, other;
    private long sku;
    record User(long id, String token) {}

    @BeforeEach void fixture() throws Exception {
        admin = user("ADMIN"); buyer = user("BUYER"); other = user("BUYER");
        String code = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",
                code, admin.id(), admin.id());
        long product = jdbc.queryForObject("SELECT id FROM catalog_product WHERE title=?", Long.class, code);
        jdbc.update("INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by) VALUES (?,?,'fixture',2000,?,?)",
                product, code, admin.id(), admin.id());
        sku = jdbc.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?", Long.class, code);
    }

    @Test void concurrentDifferentBuyersCannotExceedThreeTokens() throws Exception {
        var activity = activity(3);
        List<User> users = new ArrayList<>(List.of(buyer, other));
        for (int i = 2; i < 12; i++) users.add(user("BUYER"));
        List<String> attempts = new ArrayList<>();
        for (User user : users) attempts.add(submit(user, activity));
        expect(initialize(admin, activity), 200);
        var barrier = new CyclicBarrier(users.size());
        List<JsonNode> decisions = new ArrayList<>();
        try (var callers = Executors.newFixedThreadPool(users.size())) {
            List<Future<ResponseEntity<String>>> tasks = new ArrayList<>();
            for (int i = 0; i < users.size(); i++) {
                final int index = i;
                tasks.add(callers.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return admission(users.get(index), attempts.get(index), HttpMethod.POST);
                }));
            }
            for (var task : tasks) decisions.add(expect(task.get(20, TimeUnit.SECONDS), 202));
        }
        assertThat(decisions.stream().filter(d -> d.path("decision").asText().equals("ADMITTED")).count()).isEqualTo(3);
        assertThat(decisions.stream().filter(d -> d.path("decision").asText().equals("SOLD_OUT")).count()).isEqualTo(9);
        assertThat(remaining(activity)).isEqualTo("0");
        for (int i = 0; i < users.size(); i++) {
            assertThat(expect(admission(users.get(i), attempts.get(i), HttpMethod.POST), 202)).isEqualTo(decisions.get(i));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM purchase_attempt WHERE activity_id=? AND state='PENDING_ADMISSION'",
                Integer.class, activity.path("id").asText())).isEqualTo(12);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox", Integer.class)).isZero();
        System.out.println("DAY37 CONCURRENT buyers=12 quota=3 admitted=3 soldOut=9 remaining=0 stableReplay=true orders=0");
    }

    @Test void eightConcurrentRetriesConsumeOneTokenAndKeepTheOriginalDecision() throws Exception {
        var activity = activity(2);
        String attempt = submit(buyer, activity);
        expect(initialize(admin, activity), 200);
        var barrier = new CyclicBarrier(8);
        List<JsonNode> results = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<ResponseEntity<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) calls.add(pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return admission(buyer, attempt, HttpMethod.POST);
            }));
            for (var call : calls) results.add(expect(call.get(20, TimeUnit.SECONDS), 202));
        }
        assertThat(results.stream().distinct().count()).isOne();
        assertThat(results.getFirst().path("decision").asText()).isEqualTo("ADMITTED");
        assertThat(remaining(activity)).isEqualTo("1");
        String second = submit(other, activity);
        expect(admission(other, second, HttpMethod.POST), 202);
        assertThat(expect(admission(buyer, attempt, HttpMethod.GET), 200)).isEqualTo(results.getFirst());
        assertThat(expect(initialize(admin, activity), 200).path("remainingAtDecision").asInt()).isZero();
        System.out.println("DAY37 REPLAY requests=8 debits=1 originalRemainingSnapshot=1 currentRemaining=0");
    }

    @Test void unknownReplyIsQueriedByTheSameDurableAttemptWithoutAnotherDebit() throws Exception {
        var activity = activity(2); String attempt = submit(buyer, activity);
        expect(initialize(admin, activity), 200);
        proxy.drop.set("ADMIT");
        expect(admission(buyer, attempt, HttpMethod.POST), 503);
        assertThat(proxy.drop.get()).isNull();
        var recovered = expect(admission(buyer, attempt, HttpMethod.GET), 200);
        assertThat(recovered.path("decision").asText()).isEqualTo("ADMITTED");
        assertThat(expect(admission(buyer, attempt, HttpMethod.POST), 202)).isEqualTo(recovered);
        assertThat(remaining(activity)).isEqualTo("1");
        System.out.println("DAY37 REPLY_LOSS actualSocketClosedAfterRedisReply=true http=503 lookup=ADMITTED debits=1");
    }

    @Test void lostInitializationReplyDoesNotRefillAndMissingLedgerFailsClosed() throws Exception {
        var activity = activity(1); String attempt = submit(buyer, activity);
        proxy.drop.set("INIT");
        expect(initialize(admin, activity), 503);
        expect(initialize(admin, activity), 200);
        expect(admission(buyer, attempt, HttpMethod.POST), 202);
        try (var c = inspector.connect()) { c.sync().del(control(activity), state(activity)); }
        expect(initialize(admin, activity), 503);
        expect(admission(buyer, attempt, HttpMethod.POST), 503);
        expect(admission(buyer, attempt, HttpMethod.GET), 503);
        try (var c = inspector.connect()) { assertThat(c.sync().exists(control(activity), state(activity))).isZero(); }
        assertThat(jdbc.queryForObject("SELECT redis_initialization_started FROM flash_sale_activity WHERE id=?",
                Boolean.class, activity.path("id").asText())).isTrue();
        System.out.println("DAY37 LOSS initializationReplyLost=true sqlClaim=true ledgerDeleted=true refillBlocked=true");
    }

    @Test void sqlClaimWithoutRedisInitializationRemainsPaused() throws Exception {
        var activity = activity(1);
        jdbc.update("UPDATE flash_sale_activity SET redis_initialization_started=TRUE WHERE id=?", activity.path("id").asText());
        expect(initialize(admin, activity), 503);
        assertThat(remaining(activity)).isNull();
    }

    @Test void onlyDurableOwnedAttemptsReachRedisAndEpochChangesAreRejected() throws Exception {
        var activity = activity(2); String attempt = submit(buyer, activity);
        expect(initialize(buyer, activity), 403);
        expect(initialize(null, activity), 401);
        expect(initialize(admin, activity), 200);
        expect(admission(other, attempt, HttpMethod.POST), 404);
        expect(admission(admin, attempt, HttpMethod.POST), 403);
        expect(admission(null, attempt, HttpMethod.POST), 401);
        expect(admission(buyer, UUID.randomUUID().toString(), HttpMethod.POST), 404);
        assertThat(expect(admission(buyer, attempt, HttpMethod.GET), 200).path("decision").asText()).isEqualTo("PENDING");
        assertThat(remaining(activity)).isEqualTo("2");
        jdbc.update("UPDATE flash_sale_activity SET epoch=? WHERE id=?", UUID.randomUUID().toString(), activity.path("id").asText());
        assertThat(expect(admission(buyer, attempt, HttpMethod.POST), 409).path("code").asText()).isEqualTo("FLASH_SALE_EPOCH_CHANGED");
        expect(initialize(admin, activity), 503); // New epoch has no ledger and the one-shot claim stays held.
        assertThat(remaining(activity)).isEqualTo("2");
    }

    @Test void redisWindowUsesServerTimeAndSavedResultsSurviveWindowEnd() throws Exception {
        var activity = activity(2); String first = submit(buyer, activity); String second = submit(other, activity);
        // Fixture changes SQL window before one-shot initialization; no activity-edit API exists.
        jdbc.update("UPDATE flash_sale_activity SET starts_at=TIMESTAMPADD(HOUR,1,NOW(6)),ends_at=TIMESTAMPADD(HOUR,2,NOW(6)) WHERE id=?",
                activity.path("id").asText());
        expect(initialize(admin, activity), 200);
        assertThat(expect(admission(buyer, first, HttpMethod.POST), 202).path("decision").asText()).isEqualTo("NOT_STARTED");
        assertThat(expect(admission(buyer, first, HttpMethod.GET), 200).path("decision").asText()).isEqualTo("PENDING");
        assertThat(remaining(activity)).isEqualTo("2");

        // Independent already-ended fixture validates end rejection without changing initialized configuration.
        var ended = activity(1); String endedAttempt = submit(buyer, ended);
        jdbc.update("UPDATE flash_sale_activity SET starts_at=TIMESTAMPADD(HOUR,-1,NOW(6)),ends_at=NOW(6) WHERE id=?", ended.path("id").asText());
        expect(initialize(admin, ended), 200);
        assertThat(expect(admission(buyer, endedAttempt, HttpMethod.POST), 202).path("decision").asText()).isEqualTo("ENDED");
        assertThat(remaining(ended)).isEqualTo("1");
        assertThat(second).isNotEqualTo(first);
    }

    @Test void scriptChecksBuyerBindingKeyIntegrityAndTransactionBoundary() throws Exception {
        var activity = activity(2); String attempt = submit(buyer, activity);
        expect(initialize(admin, activity), 200);
        var model = json.treeToValue(activity, FlashSaleTypes.Activity.class);
        assertThat(redis.execute("ADMIT", model, attempt, Long.toString(buyer.id())).decision()).isEqualTo("ADMITTED");
        assertThat(redis.execute("ADMIT", model, attempt, Long.toString(other.id())).decision()).isEqualTo("IDENTITY_CONFLICT");
        assertThat(redis.execute("ADMIT", model, UUID.randomUUID().toString(), Long.toString(buyer.id())).decision()).isEqualTo("LIMIT");
        assertThat(remaining(activity)).isEqualTo("1");
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> redis.execute("LOOKUP", model, attempt, "1")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("after SQL commit");
        try (var c = inspector.connect()) {
            assertThat(c.sync().ttl(state(activity))).isEqualTo(-1L);
            c.sync().del(state(activity)); c.sync().set(state(activity), "wrong-type");
        }
        expect(initialize(admin, activity), 503);
        expect(admission(buyer, attempt, HttpMethod.POST), 503);
        System.out.println("DAY37 GUARDS buyerBinding=true noTTL=true wrongTypeBlocked=true redisOutsideSqlTransaction=true");
    }

    private JsonNode activity(int total) throws Exception {
        return expect(call(admin, HttpMethod.POST, "/api/admin/flash-sales", Map.of("title", "fixture", "skuId", Long.toString(sku),
                "salePriceCents", "1200", "totalQuantity", total, "startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(3600).toString())), 201);
    }
    private String submit(User user, JsonNode activity) throws Exception {
        return expect(call(user, HttpMethod.POST, "/api/flash-sales/" + activity.path("id").asText() + "/attempts", null), 202).path("id").asText();
    }
    private ResponseEntity<String> initialize(User user, JsonNode activity) {
        return call(user, HttpMethod.POST, "/api/admin/flash-sales/" + activity.path("id").asText() + "/admission-initialization", null);
    }
    private ResponseEntity<String> admission(User user, String attempt, HttpMethod method) {
        return call(user, method, "/api/flash-sale-attempts/" + attempt + "/admission", null);
    }
    private String control(JsonNode activity) { return "cf:flash:{" + activity.path("id").asText() + "}:control"; }
    private String state(JsonNode activity) { return "cf:flash:{" + activity.path("id").asText() + "}:" + activity.path("epoch").asText() + ":admission"; }
    private String remaining(JsonNode activity) {
        try (var c = inspector.connect()) { return c.sync().hget(state(activity), "remaining"); }
    }
    private ResponseEntity<String> call(User user, HttpMethod method, String path, Object body) {
        var headers = new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON);
        if (user != null) headers.setBearerAuth(user.token());
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }
    private JsonNode expect(ResponseEntity<String> response, int expected) throws Exception {
        var value = json.readTree(response.getBody());
        assertThat(response.getStatusCode().value()).as("HTTP code %s", value.path("code").asText()).isEqualTo(expected);
        return value;
    }
    private User user(String role) throws Exception {
        String name = "admit" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES (?,?,?)", name, passwords.encode(PASSWORD), role);
        long id = jdbc.queryForObject("SELECT id FROM app_user WHERE login_name=?", Long.class, name);
        return new User(id, expect(http.postForEntity("/api/auth/login", Map.of("loginName", name, "password", PASSWORD), String.class), 200)
                .path("accessToken").asText());
    }

    // RESP2 proxy drops a complete server reply after EVAL has executed, not before sending the request.
    static final class ReplyLossProxy implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        final AtomicReference<String> drop = new AtomicReference<>();
        final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        ReplyLossProxy(String host, int port) throws IOException {
            workers.submit(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        workers.submit(() -> relay(client, host, port));
                    } catch (IOException stopped) { break; }
                }
            });
        }
        private void relay(Socket client, String host, int port) {
            try (client; Socket upstream = new Socket(host, port)) {
                client.setSoTimeout(10000); upstream.setSoTimeout(10000);
                while (true) {
                    byte[] command = frame(client.getInputStream());
                    upstream.getOutputStream().write(command); upstream.getOutputStream().flush();
                    byte[] reply = frame(upstream.getInputStream());
                    String operation = drop.get();
                    String text = new String(command, StandardCharsets.UTF_8);
                    if (operation != null && text.contains("\r\nEVAL\r\n") && text.contains("\r\n" + operation + "\r\n")
                            && drop.compareAndSet(operation, null)) return;
                    client.getOutputStream().write(reply); client.getOutputStream().flush();
                }
            } catch (IOException disconnected) { /* Expected EOF and deliberate reply loss. */ }
        }
        private static byte[] frame(InputStream input) throws IOException {
            int type = input.read(); if (type < 0) throw new EOFException();
            var output = new ByteArrayOutputStream(); output.write(type);
            var line = new ByteArrayOutputStream();
            int next;
            while ((next = input.read()) >= 0) { output.write(next); if (next == '\n') break; line.write(next); }
            if (next < 0) throw new EOFException();
            String header = line.toString(StandardCharsets.US_ASCII).strip();
            if (type == '$') {
                int size = Integer.parseInt(header);
                if (size >= 0) { byte[] body = input.readNBytes(size + 2); if (body.length != size + 2) throw new EOFException(); output.write(body); }
            } else if (type == '*') {
                int size = Integer.parseInt(header);
                for (int i = 0; i < size; i++) output.write(frame(input));
            } else if (type != '+' && type != '-' && type != ':') throw new IOException("Unsupported RESP2 frame");
            return output.toByteArray();
        }
        public void close() throws IOException { server.close(); workers.shutdownNow(); }
    }
}
