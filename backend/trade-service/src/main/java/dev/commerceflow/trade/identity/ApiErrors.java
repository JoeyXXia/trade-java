package dev.commerceflow.trade.identity;

import org.springframework.dao.*;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class ApiErrors {
    @ExceptionHandler(dev.commerceflow.trade.payments.PaymentTypes.Invalid.class)
    ResponseEntity<ErrorBody> paymentInvalid(Exception ignored){return error(400,"INVALID_PAYMENT_EVENT","Invalid payment event");}
    @ExceptionHandler(dev.commerceflow.trade.payments.PaymentTypes.Unauthorized.class)
    ResponseEntity<ErrorBody> paymentSignature(Exception ignored){return error(401,"INVALID_PAYMENT_SIGNATURE","Invalid payment signature");}
    @ExceptionHandler({dev.commerceflow.trade.payments.PaymentTypes.Unavailable.class,dev.commerceflow.trade.payments.PaymentTypes.RemoteMissing.class})
    ResponseEntity<ErrorBody> providerUnavailable(Exception ignored){return error(503,"PROVIDER_UNAVAILABLE","Payment outcome unknown; query or retry same order");}
    @ExceptionHandler(dev.commerceflow.trade.payments.PaymentTypes.Conflict.class)
    ResponseEntity<ErrorBody> paymentConflict(dev.commerceflow.trade.payments.PaymentTypes.Conflict ex){return error(409,ex.code,"Payment state conflict");}
    @ExceptionHandler(dev.commerceflow.trade.orders.OrderTypes.Conflict.class)
    ResponseEntity<ErrorBody> orderConflict(Exception ignored) { return error(409, "IDEMPOTENCY_CONFLICT", "Request key already used with different content"); }
    @ExceptionHandler(org.springframework.web.bind.MissingRequestHeaderException.class)
    ResponseEntity<ErrorBody> missingHeader(Exception ignored) { return error(400, "INVALID_REQUEST", "Required request header missing"); }
    @ExceptionHandler(dev.commerceflow.trade.pricing.PricingTypes.Conflict.class)
    ResponseEntity<ErrorBody> pricingConflict(dev.commerceflow.trade.pricing.PricingTypes.Conflict ex) { return error(409, ex.code, "Coupon or pricing state conflict"); }
    public record ErrorBody(String code, String message, String traceId) {
        public ErrorBody(String code, String message) { this(code, message, TraceIds.current()); }
    }
    @ExceptionHandler(dev.commerceflow.trade.inventory.InventoryTypes.Invalid.class)
    ResponseEntity<ErrorBody> inventoryInput(Exception ignored) { return error(400, "INVALID_REQUEST", "Invalid request"); }
    @ExceptionHandler(dev.commerceflow.trade.inventory.InventoryTypes.Missing.class)
    ResponseEntity<ErrorBody> inventoryMissing(Exception ignored) { return error(404, "NOT_FOUND", "Resource not found"); }
    @ExceptionHandler(dev.commerceflow.trade.inventory.InventoryTypes.Conflict.class)
    ResponseEntity<ErrorBody> inventoryConflict(dev.commerceflow.trade.inventory.InventoryTypes.Conflict ex) { return error(409, ex.code, "Inventory state conflict; reload and retry"); }
    @ExceptionHandler(dev.commerceflow.trade.catalog.CatalogTypes.Invalid.class)
    ResponseEntity<ErrorBody> catalogInput(Exception ignored) { return error(400, "INVALID_REQUEST", "Invalid request"); }
    @ExceptionHandler(dev.commerceflow.trade.catalog.CatalogTypes.Missing.class)
    ResponseEntity<ErrorBody> catalogMissing(Exception ignored) { return error(404, "NOT_FOUND", "Resource not found"); }
    @ExceptionHandler(dev.commerceflow.trade.catalog.CatalogTypes.Conflict.class)
    ResponseEntity<ErrorBody> catalogConflict(dev.commerceflow.trade.catalog.CatalogTypes.Conflict ex) { return error(409, ex.code, "Catalog state conflict; reload and retry"); }
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class, AuthService.InvalidInput.class})
    ResponseEntity<ErrorBody> invalid(Exception ignored) { return error(400, "INVALID_REQUEST", "Invalid request"); }
    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ErrorBody> credentials(AuthenticationException ignored) { return error(401, "INVALID_CREDENTIALS", "Invalid credentials"); }
    @ExceptionHandler(LoginThrottle.Limited.class)
    ResponseEntity<ErrorBody> limited(LoginThrottle.Limited ignored) {
        return ResponseEntity.status(429).header("Retry-After", "60")
            .body(new ErrorBody("LOGIN_THROTTLED", "Try again later"));
    }
    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ErrorBody> duplicate(DuplicateKeyException ignored) { return error(409, "LOGIN_NAME_UNAVAILABLE", "Login name unavailable"); }
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ErrorBody> database(DataAccessException ignored) { return error(503, "DEPENDENCY_UNAVAILABLE", "Service temporarily unavailable"); }
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    ResponseEntity<ErrorBody> forbidden(Exception ignored) { return error(403, "FORBIDDEN", "Access denied"); }
    @ExceptionHandler({UserAdministration.NotFound.class, org.springframework.web.servlet.resource.NoResourceFoundException.class})
    ResponseEntity<ErrorBody> missing(Exception ignored) { return error(404, "NOT_FOUND", "Resource not found"); }
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    ResponseEntity<ErrorBody> parameter(Exception ignored) { return error(400, "INVALID_REQUEST", "Invalid request"); }
    private static ResponseEntity<ErrorBody> error(int status, String code, String message) {
        return ResponseEntity.status(status).body(new ErrorBody(code, message));
    }
}
