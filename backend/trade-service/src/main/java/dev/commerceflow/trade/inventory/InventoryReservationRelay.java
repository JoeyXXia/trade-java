package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@Profile("database & inventory-saga")
@EnableScheduling
public class InventoryReservationRelay {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryReservationRelay.class);
    private final InventoryReservationSaga saga;
    private final ObjectMapper json;
    private final URI origin;
    private final String token;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    InventoryReservationRelay(InventoryReservationSaga saga, ObjectMapper json,
                              @Value("${commerceflow.inventory.origin}") URI origin,
                              @Value("${commerceflow.inventory.command-token}") String token) {
        if (!"http".equals(origin.getScheme()) || !"127.0.0.1".equals(origin.getHost()) || origin.getPort() < 1
                || !origin.getPath().isEmpty() || origin.getQuery() != null || origin.getFragment() != null
                || origin.getUserInfo() != null || !token.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Inventory relay requires a loopback origin and generated token");
        }
        this.saga = saga;
        this.json = json;
        this.origin = origin;
        this.token = token;
    }

    @Scheduled(fixedDelayString = "${commerceflow.inventory.delay-ms:500}",
            initialDelayString = "${commerceflow.inventory.delay-ms:500}")
    public void dispatchOne() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Inventory relay cannot run inside a Trade transaction");
        }
        var command = saga.claim();
        if (command == null) {
            return;
        }
        JsonNode outcome;
        try {
            String path = "/internal/inventory/v1/reservations/" + command.order();
            outcome = command.attempt() > 1 ? request(path + "/commands/" + command.id(), null) : null;
            if (outcome == null) {
                outcome = request(path + "/" + command.purpose().kind.toLowerCase(Locale.ROOT),
                        command.payload());
            }
            if (outcome == null) {
                throw new IOException("No inventory outcome");
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            saga.retry(command, "INVENTORY_INTERRUPTED");
            return;
        } catch (HttpFailure failure) {
            saga.retry(command, "INVENTORY_HTTP_" + failure.status);
            return;
        } catch (IOException failure) {
            saga.retry(command, "INVENTORY_RESPONSE_UNKNOWN");
            return;
        }
        try {
            saga.apply(command, outcome);
        } catch (RuntimeException failure) {
            saga.retry(command, "INVENTORY_RESULT_NOT_APPLIED");
        }
    }

    @Scheduled(fixedDelayString = "${commerceflow.inventory.expiry-delay-ms:60000}",
            initialDelayString = "${commerceflow.inventory.expiry-delay-ms:60000}")
    public void cancelExpired() {
        for (var candidate : saga.expiredOrders()) {
            try {
                saga.expire(candidate);
            } catch (RuntimeException failure) {
                LOG.warn("Inventory reservation expiry retained for retry: order={}, failure={}",
                        candidate.order(), failure.getClass().getSimpleName());
            }
        }
    }

    private JsonNode request(String path, String body) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token);
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (body == null && response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new HttpFailure(response.statusCode());
        }
        return json.readTree(response.body());
    }

    private static final class HttpFailure extends IOException {
        final int status;

        HttpFailure(int status) {
            this.status = status;
        }
    }
}
