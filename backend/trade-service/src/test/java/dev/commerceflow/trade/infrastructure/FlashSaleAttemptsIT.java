package dev.commerceflow.trade.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("database")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class FlashSaleAttemptsIT {
    private static final String PASSWORD = "fixture-password-123";
    private static final byte[] SECRET = new byte[64];
    static { new java.security.SecureRandom().nextBytes(SECRET); }

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>(TestImages.locked("MYSQL_IMAGE", "mysql"))
            .withDatabaseName("flash_sale").withUsername("flash_sale_test")
            .withPassword(UUID.randomUUID().toString());

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry props) {
        Flyway.configure().dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        props.add("spring.datasource.url", MYSQL::getJdbcUrl);
        props.add("spring.datasource.username", MYSQL::getUsername);
        props.add("spring.datasource.password", MYSQL::getPassword);
        props.add("commerceflow.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(SECRET));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    private User admin;
    private User buyer;
    private User other;
    private long sku;

    record User(long id, String token) {}

    @BeforeEach
    void fixture() throws Exception {
        admin = user("ADMIN");
        buyer = user("BUYER");
        other = user("BUYER");
        String code = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_product(title,description,published,created_by,updated_by) VALUES (?,'fixture',TRUE,?,?)",
                code, admin.id(), admin.id());
        long product = jdbc.queryForObject("SELECT id FROM catalog_product WHERE title=?", Long.class, code);
        jdbc.update("""
                INSERT INTO catalog_sku(product_id,sku_code,name,price_cents,created_by,updated_by)
                VALUES (?,?,'fixture',2000,?,?)
                """, product, code, admin.id(), admin.id());
        sku = jdbc.queryForObject("SELECT id FROM catalog_sku WHERE sku_code=?", Long.class, code);
    }

    @Test
    void rejectsNewIntentsOutsideTheDatabaseWindow() throws Exception {
        var input = input(Instant.now().plusSeconds(3600), Instant.now().plusSeconds(7200), 1);
        String activity = expect(call(admin, HttpMethod.POST, "/api/admin/flash-sales", input), 201).path("id").asText();
        assertThat(expect(submit(buyer, activity), 409).path("code").asText()).isEqualTo("FLASH_SALE_NOT_STARTED");
        assertThat(count(activity)).isZero();
        jdbc.update("UPDATE flash_sale_activity SET starts_at=TIMESTAMPADD(HOUR,-2,CURRENT_TIMESTAMP(6)),ends_at=CURRENT_TIMESTAMP(6) WHERE id=?", activity);
        assertThat(expect(submit(buyer, activity), 409).path("code").asText()).isEqualTo("FLASH_SALE_ENDED");
        assertThat(count(activity)).isZero();
    }

    @Test
    void concurrentRetriesProduceOneDurableNumberAndReplayAfterWindowEnd() throws Exception {
        JsonNode activity = activity(1);
        String id = activity.path("id").asText();
        var start = new CyclicBarrier(8);
        var receipts = new ArrayList<JsonNode>();
        try (var callers = Executors.newFixedThreadPool(8)) {
            var tasks = new ArrayList<java.util.concurrent.Future<ResponseEntity<String>>>();
            for (int request = 0; request < 8; request++) {
                tasks.add(callers.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return submit(buyer, id);
                }));
            }
            for (var task : tasks) {
                receipts.add(expect(task.get(20, TimeUnit.SECONDS), 202));
            }
        }
        String attempt = receipts.getFirst().path("id").asText();
        assertThat(receipts.stream().map(row -> row.path("id").asText()).distinct().toList()).containsExactly(attempt);
        assertThat(receipts.getFirst().path("state").asText()).isEqualTo("PENDING_ADMISSION");
        assertThat(receipts.getFirst().path("quantity").asInt()).isOne();
        assertThat(receipts.getFirst().path("salePriceCents").asText()).isEqualTo("1200");
        assertThat(receipts.getFirst().path("epoch")).isEqualTo(activity.path("epoch"));
        assertThat(count(id)).isOne();
        jdbc.update("UPDATE flash_sale_activity SET ends_at=CURRENT_TIMESTAMP(6) WHERE id=?", id);
        assertThat(expect(submit(buyer, id), 202).path("id").asText()).isEqualTo(attempt);
        assertThat(expect(submit(other, id), 409).path("code").asText()).isEqualTo("FLASH_SALE_ENDED");
        assertThat(expect(call(buyer, HttpMethod.GET, "/api/flash-sale-attempts/" + attempt, null), 200).path("id").asText())
                .isEqualTo(attempt);
        System.out.println("DAY36 CONCURRENT requests=8 uniqueAttempts=1 replayAfterEnd=true stableEpoch=true state=PENDING_ADMISSION");
    }

    @Test
    void databaseConstraintsRejectAnotherActiveAttemptAndInvalidModels() throws Exception {
        String id = activity(1).path("id").asText();
        expect(submit(buyer, id), 202);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO purchase_attempt(id,activity_id,buyer_id,epoch,sale_price_cents)
                SELECT ?,activity_id,buyer_id,epoch,sale_price_cents FROM purchase_attempt WHERE activity_id=?
                """, UUID.randomUUID().toString(), id)).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE purchase_attempt SET quantity=2 WHERE activity_id=?", id))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE purchase_attempt SET qualification_held=FALSE WHERE activity_id=?", id))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE flash_sale_activity SET per_user_limit=2 WHERE id=?", id))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE flash_sale_activity SET ends_at=starts_at WHERE id=?", id))
                .isInstanceOf(DataAccessException.class);
        assertThat(count(id)).isOne();
    }

    @Test
    void authenticatedIdentityControlsCreationSubmissionAndPrivateQueries() throws Exception {
        var input = input(Instant.now().minusSeconds(60), Instant.now().plusSeconds(3600), 1);
        expect(call(null, HttpMethod.POST, "/api/admin/flash-sales", input), 401);
        expect(call(buyer, HttpMethod.POST, "/api/admin/flash-sales", input), 403);
        String activity = activity(1).path("id").asText();
        expect(submit(null, activity), 401);
        expect(submit(admin, activity), 403);
        String attempt = expect(submit(buyer, activity), 202).path("id").asText();
        expect(call(other, HttpMethod.GET, "/api/flash-sale-attempts/" + attempt, null), 404);
        expect(call(null, HttpMethod.GET, "/api/flash-sale-attempts/" + attempt, null), 401);
        expect(call(admin, HttpMethod.GET, "/api/flash-sale-attempts/" + attempt, null), 403);
        expect(call(buyer, HttpMethod.GET, "/api/flash-sale-attempts/not-a-uuid", null), 400);
        expect(call(null, HttpMethod.GET, "/api/flash-sales/" + activity, null), 401);
    }

    @Test
    void recordsIntentWithoutConsumingTheQuotaOrCreatingAnOrder() throws Exception {
        String activity = activity(1).path("id").asText();
        var first = expect(submit(buyer, activity), 202);
        var second = expect(submit(other, activity), 202);
        assertThat(first.path("id")).isNotEqualTo(second.path("id"));
        assertThat(count(activity)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT total_quantity FROM flash_sale_activity WHERE id=?", Integer.class, activity)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_order", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_saga_outbox", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trade_outbox", Integer.class)).isZero();
        System.out.println("DAY36 INTENT buyers=2 quota=1 attempts=2 orders=0 inventoryCommands=0");
    }

    @Test
    void failedAttemptInsertRollsBackAndTheOriginalBuyerCanRetry() throws Exception {
        String activity = activity(1).path("id").asText();
        jdbc.execute("ALTER TABLE purchase_attempt ADD CONSTRAINT fixture_attempt_failure CHECK(activity_id<>" + activity + ")");
        try {
            expect(submit(buyer, activity), 503);
            assertThat(count(activity)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE purchase_attempt DROP CHECK fixture_attempt_failure");
        }
        expect(submit(buyer, activity), 202);
        assertThat(count(activity)).isOne();
    }

    @Test
    void oldEpochIntentsRemainQueryableAndBlockSilentReenrollment() throws Exception {
        String activity = activity(1).path("id").asText();
        JsonNode original = expect(submit(buyer, activity), 202);
        jdbc.update("UPDATE flash_sale_activity SET epoch=? WHERE id=?", UUID.randomUUID().toString(), activity);
        assertThat(expect(submit(buyer, activity), 409).path("code").asText()).isEqualTo("FLASH_SALE_EPOCH_CHANGED");
        assertThat(expect(call(buyer, HttpMethod.GET, "/api/flash-sale-attempts/" + original.path("id").asText(), null), 200))
                .isEqualTo(original);
        assertThat(count(activity)).isOne();
    }

    @Test
    void validatesWindowSkuPriceAndStrictNumericTypes() throws Exception {
        var normal = input(Instant.now().minusSeconds(60), Instant.now().plusSeconds(3600), 1);
        for (var invalid : java.util.List.of(
                Map.entry("totalQuantity", (Object) 0), Map.entry("totalQuantity", (Object) "1"),
                Map.entry("totalQuantity", (Object) 1.5), Map.entry("salePriceCents", (Object) 1200),
                Map.entry("salePriceCents", (Object) "9223372036854775807"), Map.entry("startsAt", (Object) "invalid"),
                Map.entry("endsAt", (Object) normal.get("startsAt")), Map.entry("title", (Object) " "))) {
            var request = new java.util.HashMap<>(normal);
            request.put(invalid.getKey(), invalid.getValue());
            expect(call(admin, HttpMethod.POST, "/api/admin/flash-sales", request), 400);
        }
        jdbc.update("UPDATE catalog_sku SET enabled=FALSE WHERE id=?", sku);
        expect(call(admin, HttpMethod.POST, "/api/admin/flash-sales", normal), 409);
    }

    private long count(String activity) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM purchase_attempt WHERE activity_id=?", Long.class, activity);
    }

    private Map<String, Object> input(Instant starts, Instant ends, int quantity) {
        return Map.of("title", "fixture", "skuId", Long.toString(sku), "salePriceCents", "1200",
                "totalQuantity", quantity, "startsAt", starts.toString(), "endsAt", ends.toString());
    }

    private JsonNode activity(int quantity) throws Exception {
        return expect(call(admin, HttpMethod.POST, "/api/admin/flash-sales",
                input(Instant.now().minusSeconds(60), Instant.now().plusSeconds(3600), quantity)), 201);
    }

    private ResponseEntity<String> submit(User user, String activity) {
        return call(user, HttpMethod.POST, "/api/flash-sales/" + activity + "/attempts", null);
    }

    private ResponseEntity<String> call(User user, HttpMethod method, String path, Object body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (user != null) {
            headers.setBearerAuth(user.token());
        }
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    private JsonNode expect(ResponseEntity<String> response, int expected) throws Exception {
        var value = json.readTree(response.getBody());
        assertThat(response.getStatusCode().value()).as("HTTP error code %s", value.path("code").asText()).isEqualTo(expected);
        return value;
    }

    private User user(String role) throws Exception {
        String name = "flash" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("INSERT INTO app_user(login_name,password_hash,role) VALUES (?,?,?)", name, passwords.encode(PASSWORD), role);
        long id = jdbc.queryForObject("SELECT id FROM app_user WHERE login_name=?", Long.class, name);
        var login = expect(http.postForEntity("/api/auth/login", Map.of("loginName", name, "password", PASSWORD), String.class), 200);
        return new User(id, login.path("accessToken").asText());
    }
}
