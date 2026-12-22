package dev.commerceflow.trade.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.commerceflow.trade.catalog.CatalogTypes.Missing;
import dev.commerceflow.trade.payments.PaymentProtocol;
import dev.commerceflow.trade.payments.PaymentTypes;
import dev.commerceflow.trade.payments.ProviderClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("database & inventory-saga & payments")
class InventoryReconciliation {
    private final InventoryReconciliationStore store;
    private final InventoryReservationRelay relay;
    private final InventoryReservationSaga saga;
    private final ProviderClient provider;
    private final PaymentProtocol paymentProtocol;
    private final ObjectMapper json;

    InventoryReconciliation(InventoryReconciliationStore store, InventoryReservationRelay relay,
                            InventoryReservationSaga saga, ProviderClient provider,
                            PaymentProtocol paymentProtocol, ObjectMapper json) {
        this.store = store;
        this.relay = relay;
        this.saga = saga;
        this.provider = provider;
        this.paymentProtocol = paymentProtocol;
        this.json = json;
    }

    record CommandView(String commandId, String version, String purpose, String tradeStatus,
                       String lastError, int attempts, boolean inFlight, String tradeEventId) {}
    record Receipt(String state, String eventId, String rejectionCode) {}
    record Payment(String state, String paymentId) {}
    record Report(String orderId, String orderState, Instant tradeReadAt, List<CommandView> commands,
                  String observedCommandId, Receipt inventory, Instant inventoryReadAt, String tradePayment,
                  Payment provider, Instant providerReadAt, List<String> followUp) {}

    Report inspect(long orderId, UUID requestedCommand) {
        var snapshot = store.snapshot(orderId);
        var tradeReadAt = Instant.now();
        var order = snapshot.order();
        var latest = snapshot.entries().getLast();
        var entry = requestedCommand == null ? latest : snapshot.entries().stream()
                .filter(value -> value.command().id().equals(requestedCommand.toString()))
                .findFirst().orElseThrow(Missing::new);
        var receipt = receipt(entry.command());
        var inventoryReadAt = Instant.now();
        var payment = payment(orderId, order);
        var providerReadAt = Instant.now();
        var actions = new ArrayList<String>();
        if (entry == latest && InventoryReconciliationStore.canExpedite(order, entry) && !entry.leased()) {
            actions.add("RETRY_EXISTING_INVENTORY_COMMAND");
        }
        if ("MISMATCH".equals(receipt.state()) || (!"PENDING".equals(entry.status())
                && !Objects.equals(entry.eventId(), receipt.eventId()))
                || (entry == latest && "REJECTED".equals(entry.status())
                    && entry.command().purpose() != InventoryReservationSaga.Purpose.RESERVE)) {
            actions.add("REVIEW_INVENTORY_RECEIPT");
        }
        if ("CLOSING".equals(order.state()) && latest.command().purpose() != InventoryReservationSaga.Purpose.CLOSE) {
            actions.add("USE_EXISTING_PAYMENT_CLOSURE");
        }
        if ("RESERVING".equals(order.state()) && order.reservationExpired()) {
            actions.add("WAIT_FOR_RESERVATION_EXPIRY");
        }
        if ("MISMATCH".equals(payment.state()) || "UNAVAILABLE".equals(payment.state())
                || ("PAID".equals(payment.state()) && !Objects.equals(payment.paymentId(), order.paymentId()))
                || (order.paymentId() != null && !"PAID".equals(payment.state()))) {
            actions.add("REVIEW_PAYMENT");
        }
        var commands = snapshot.entries().stream().map(value -> {
            var command = value.command();
            return new CommandView(command.id(), Long.toString(command.version()), command.purpose().name(),
                    value.status(), value.error(), command.attempt(), value.leased(), value.eventId());
        }).toList();
        String localPayment = order.paymentId() != null ? "RECORDED" : order.intentId() != null ? "ATTEMPT_ONLY" : "NONE";
        return new Report(Long.toString(orderId), order.state(), tradeReadAt, commands, entry.command().id(),
                receipt, inventoryReadAt, localPayment, payment, providerReadAt, List.copyOf(actions));
    }

    private Receipt receipt(InventoryReservationSaga.Command command) {
        try {
            var response = relay.lookup(command);
            if (response == null) {
                return new Receipt("ABSENT", null, null);
            }
            var result = saga.validateResult(command, response);
            return new Receipt(result.accepted() ? "ACCEPTED" : "REJECTED", result.eventId(), result.code());
        } catch (IllegalArgumentException malformed) {
            return new Receipt("MISMATCH", null, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Receipt("UNAVAILABLE", null, null);
        } catch (IOException unavailable) {
            return new Receipt("UNAVAILABLE", null, null);
        }
    }

    private Payment payment(long orderId, InventoryReconciliationStore.Order order) {
        if (order.intentId() == null) {
            return new Payment("NOT_QUERIED", null);
        }
        try {
            var view = provider.request("GET", "/api/provider/intents/" + order.intentId(), new byte[0]);
            var state = view.path("state").asText();
            String orderNumber = Long.toString(orderId);
            boolean tombstone = "CLOSED".equals(state) && view.path("orderId").isNull()
                    && view.path("amountCents").isNull() && view.path("currency").isNull();
            boolean details = orderNumber.equals(view.path("orderId").textValue())
                    && order.amount().equals(view.path("amountCents").textValue()) && "CNY".equals(view.path("currency").textValue());
            if (!order.intentId().equals(view.path("id").textValue()) || (!tombstone && !details)
                    || !Set.of("OPEN", "CLOSED", "PAID").contains(state)) {
                return new Payment("MISMATCH", null);
            }
            if (!"PAID".equals(state)) {
                return new Payment(state, null);
            }
            var receipt = view.path("receipt");
            String payload = receipt.path("payload").textValue();
            if (payload == null) {
                return new Payment("MISMATCH", null);
            }
            byte[] raw = payload.getBytes(StandardCharsets.UTF_8);
            if (raw.length > 16384 || !paymentProtocol.valid(raw, receipt.path("signature").textValue())) {
                return new Payment("MISMATCH", null);
            }
            var event = json.readTree(raw);
            if (event == null || !event.path("schemaVersion").isInt() || event.path("schemaVersion").intValue() != 1
                    || !"PAYMENT_SUCCEEDED".equals(event.path("eventType").textValue())
                    || !order.intentId().equals(event.path("intentId").textValue())
                    || !orderNumber.equals(event.path("orderId").textValue())
                    || !order.amount().equals(event.path("amountCents").textValue())
                    || !"CNY".equals(event.path("currency").textValue())) {
                return new Payment("MISMATCH", null);
            }
            String paymentId = event.path("paymentId").asText();
            if (!UUID.fromString(paymentId).toString().equals(paymentId)) {
                return new Payment("MISMATCH", null);
            }
            return new Payment(state, paymentId);
        } catch (PaymentTypes.RemoteMissing missing) {
            return new Payment("ABSENT", null);
        } catch (PaymentTypes.Unavailable | PaymentTypes.Conflict unavailable) {
            return new Payment("UNAVAILABLE", null);
        } catch (IOException | IllegalArgumentException invalid) {
            return new Payment("MISMATCH", null);
        }
    }
}
