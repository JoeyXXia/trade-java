package dev.commerceflow.contracts.inventory.v1;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import java.util.List;
import org.junit.jupiter.api.Test;
import static dev.commerceflow.contracts.inventory.v1.InventoryV1.*;
import static org.junit.jupiter.api.Assertions.*;

class InventoryV1ContractTest {
    private static final String RESERVE = """
            {
              "schemaVersion": 1,
              "commandId": "124d7812-225b-472c-9c31-a09a1aaf642b",
              "orderId": "9007199254740993",
              "buyerId": "101",
              "operationVersion": "1",
              "lines": [{"skuId": "9223372036854775807", "quantity": 2}]
            }
            """;
    private static final String RELEASE = """
            {
              "schemaVersion": 1,
              "commandId": "ce8e7b4b-82f2-4fa2-b22c-2a847b2f8e91",
              "orderId": "9007199254740993",
              "buyerId": "101",
              "operationVersion": "2",
              "reason": "ORDER_CANCELLED"
            }
            """;
    private static final String OUTCOME = """
            {
              "schemaVersion": 1,
              "eventId": "5fe88023-d5e1-4f40-a0e0-891b2aeebbd4",
              "eventType": "INVENTORY_RELEASED",
              "commandId": "ce8e7b4b-82f2-4fa2-b22c-2a847b2f8e91",
              "orderId": "9007199254740993",
              "operationVersion": "2",
              "occurredAt": "2026-12-17T06:55:00Z",
              "traceId": "4fa18692-3196-4b43-b496-18bb7879129a",
              "rejectionCode": null
            }
            """;

    // Reference binding for the v1 examples. The future transport must enforce these token types.
    private final JsonMapper json = JsonMapper.builder().findAndAddModules()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .withCoercionConfig(LogicalType.Textual, c -> c.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail))
            .withCoercionConfig(LogicalType.Integer, c -> c.setCoercion(CoercionInputShape.String, CoercionAction.Fail))
            .build();

    @Test
    void roundTripsLargeIdentifiersAndPreservesCommandCorrelation() throws Exception {
        var reserve = roundTrip(RESERVE, Reserve.class);
        var release = roundTrip(RELEASE, Release.class);
        var outcome = roundTrip(OUTCOME, Outcome.class);
        assertEquals("9007199254740993", reserve.orderId());
        assertEquals("9223372036854775807", reserve.lines().getFirst().skuId());
        assertEquals(release.commandId(), outcome.commandId());
        assertEquals(release.operationVersion(), outcome.operationVersion());
        assertEquals("1", reserve.operationVersion());
        assertEquals(VERSION, release.schemaVersion());
    }

    @Test
    void acceptsAnAdditiveFieldAtTheSameSchemaVersion() throws Exception {
        String withExtension = RESERVE.replace("\"buyerId\":", "\"optionalHint\":true, \"buyerId\":");
        assertEquals(json.readValue(RESERVE, Reserve.class), json.readValue(withExtension, Reserve.class));
    }

    @Test
    void rejectsUnsupportedVersionsAndNumericOrOutOfRangeIdentifiers() {
        rejectReserve(RESERVE.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2"));
        rejectReserve(RESERVE.replace("\"schemaVersion\": 1", "\"schemaVersion\": \"1\""));
        rejectReserve(RESERVE.replace("\"9007199254740993\"", "9007199254740993"));
        rejectReserve(RESERVE.replace("9223372036854775807", "9223372036854775808"));
        rejectReserve(RESERVE.replace("\"operationVersion\": \"1\"", "\"operationVersion\": \"0\""));
    }

    @Test
    void rejectsDuplicateSkuAndInvalidQuantities() {
        for (String quantity : List.of("0", "1000", "2.5", "\"2\"")) {
            rejectReserve(RESERVE.replace("\"quantity\": 2", "\"quantity\": " + quantity));
        }
        rejectReserve(RESERVE.replace("}]", "}, {\"skuId\":\"9223372036854775807\",\"quantity\":1}]"));
    }

    @Test
    void rejectsARejectedOutcomeWithoutAReasonCode() throws Exception {
        String rejected = OUTCOME.replace("INVENTORY_RELEASED", "INVENTORY_REJECTED");
        assertThrows(JsonProcessingException.class, () -> json.readValue(rejected, Outcome.class));
        var outcome = roundTrip(rejected.replace(": null", ": \"INSUFFICIENT_STOCK\""), Outcome.class);
        assertEquals("INSUFFICIENT_STOCK", outcome.rejectionCode());
    }

    private <T> T roundTrip(String sample, Class<T> type) throws Exception {
        T dto = json.readValue(sample, type);
        assertEquals(json.readTree(sample), json.readTree(json.writeValueAsString(dto)));
        return dto;
    }

    private void rejectReserve(String input) {
        assertThrows(JsonProcessingException.class, () -> json.readValue(input, Reserve.class));
    }
}
