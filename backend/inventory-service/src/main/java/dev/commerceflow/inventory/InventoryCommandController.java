package dev.commerceflow.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import dev.commerceflow.contracts.inventory.v1.InventoryV1.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/inventory/v1/reservations/{orderId}")
class InventoryCommandController {
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private final InventoryCommands commands;
    private final ObjectMapper reader;
    private final byte[] authorization;

    InventoryCommandController(InventoryCommands commands, ObjectMapper json,
                               @Value("${inventory.command-token}") String token) {
        if (!token.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Generate a 64-character hex inventory command token");
        }
        this.commands = commands;
        authorization = ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
        reader = json.copy().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        reader.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        reader.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.String, CoercionAction.Fail);
    }

    @PostMapping(path = "/reserve", consumes = "application/json")
    Outcome reserve(@PathVariable String orderId, HttpServletRequest request) throws IOException {
        authorize(request);
        var command = read(request, Reserve.class);
        match(orderId, command.orderId());
        return commands.reserve(command);
    }

    @PostMapping(path = "/release", consumes = "application/json")
    Outcome release(@PathVariable String orderId, HttpServletRequest request) throws IOException {
        authorize(request);
        var command = read(request, Release.class);
        match(orderId, command.orderId());
        return commands.release(command);
    }

    @PostMapping(path = "/ship", consumes = "application/json")
    Outcome ship(@PathVariable String orderId, HttpServletRequest request) throws IOException {
        authorize(request);
        var command = read(request, Movement.class);
        match(orderId, command.orderId());
        return commands.ship(command);
    }

    @PostMapping(path = "/return", consumes = "application/json")
    Outcome returned(@PathVariable String orderId, HttpServletRequest request) throws IOException {
        authorize(request);
        var command = read(request, Movement.class);
        match(orderId, command.orderId());
        return commands.returned(command);
    }

    @GetMapping("/commands/{commandId}")
    Outcome result(@PathVariable String orderId, @PathVariable UUID commandId, HttpServletRequest request) {
        authorize(request);
        try {
            long id = Long.parseLong(orderId);
            if (id <= 0 || !Long.toString(id).equals(orderId)) {
                throw new NumberFormatException();
            }
            return commands.result(id, commandId);
        } catch (NumberFormatException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid inventory order ID");
        }
    }

    @ExceptionHandler(InventoryCommands.CommandConflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void conflict() {}

    @ExceptionHandler(InventoryCommands.UnknownCommand.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    void unknown() {}

    private void authorize(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    private <T> T read(HttpServletRequest request, Class<T> type) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        }
        try {
            T decoded = reader.readValue(body, type);
            if (decoded != null) {
                return decoded;
            }
        } catch (JsonProcessingException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid inventory command");
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing inventory command");
    }

    private static void match(String path, String body) {
        if (!path.equals(body)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Inventory order ID mismatch");
        }
    }
}
