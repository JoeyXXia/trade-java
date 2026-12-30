package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.identity.ApiErrors.ErrorBody;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
@Profile("database")
public class FlashSaleLoadErrors {
    @ExceptionHandler(FlashSaleLoadPolicy.QueueFull.class)
    ResponseEntity<ErrorBody> backlog() {
        return ResponseEntity.status(429).header("Retry-After","1")
                .body(new ErrorBody("FLASH_SALE_QUEUE_FULL","Pending attempts are full; retry without changing the original attempt"));
    }
}
