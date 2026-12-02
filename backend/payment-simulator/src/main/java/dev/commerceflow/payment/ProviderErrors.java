package dev.commerceflow.payment;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
@RestControllerAdvice @Profile("provider")
public class ProviderErrors {
 @ExceptionHandler({ProviderIntents.Invalid.class,org.springframework.http.converter.HttpMessageNotReadableException.class}) ResponseEntity<?> invalid(HttpServletRequest r){return error(400,"INVALID_REQUEST",r);}
 @ExceptionHandler(ProviderIntents.Missing.class) ResponseEntity<?> missing(HttpServletRequest r){return error(404,"NOT_FOUND",r);}
 @ExceptionHandler(ProviderIntents.Conflict.class) ResponseEntity<?> conflict(ProviderIntents.Conflict e,HttpServletRequest r){return error(409,e.code,r);}
 @ExceptionHandler(org.springframework.dao.DataAccessException.class) ResponseEntity<?> database(HttpServletRequest r){return error(503,"DEPENDENCY_UNAVAILABLE",r);}
 private ResponseEntity<?> error(int status,String code,HttpServletRequest r){return ResponseEntity.status(status).body(java.util.Map.of("code",code,"message","Provider request rejected","traceId",String.valueOf(r.getAttribute("provider.trace"))));}
}
