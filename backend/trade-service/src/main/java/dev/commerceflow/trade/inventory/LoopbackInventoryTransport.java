package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("database & inventory-saga & !inventory-discovery")
final class LoopbackInventoryTransport implements InventoryCommandTransport {
    private final ObjectMapper json;
    private final URI origin;
    private final String authorization;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    LoopbackInventoryTransport(ObjectMapper json, @Value("${commerceflow.inventory.origin}") URI origin,
                               @Value("${commerceflow.inventory.command-token}") String token) {
        if (!"http".equals(origin.getScheme()) || !"127.0.0.1".equals(origin.getHost()) || origin.getPort() < 1
                || !origin.getPath().isEmpty() || origin.getQuery() != null || origin.getFragment() != null
                || origin.getUserInfo() != null) {
            throw new IllegalArgumentException("Inventory relay requires a loopback origin");
        }
        this.json = json;
        this.origin = origin;
        this.authorization = InventoryCommandTransport.bearer(token);
    }

    @Override
    public JsonNode exchange(InventoryReservationSaga.Command command, boolean query) throws IOException, InterruptedException {
        String path = "/internal/inventory/v1/reservations/" + command.order() + "/"
                + (query ? "commands/" + command.id() : command.purpose().kind.toLowerCase(java.util.Locale.ROOT));
        var builder = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", authorization).header("X-Trace-Id", command.traceId());
        if (query) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(command.payload()));
        }
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (query && response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new HttpFailure(response.statusCode());
        }
        return json.readTree(response.body());
    }
}
