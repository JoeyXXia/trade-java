package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;

interface InventoryCommandTransport {
    JsonNode exchange(InventoryReservationSaga.Command command, boolean query) throws IOException, InterruptedException;

    static String bearer(String token) {
        if (!token.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Inventory relay requires a generated token");
        }
        return "Bearer " + token;
    }

    final class HttpFailure extends IOException {
        final int status;

        HttpFailure(int status) {
            this.status = status;
        }
    }
}
