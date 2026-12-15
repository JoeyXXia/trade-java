package dev.commerceflow.trade.messaging;

import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("database & messaging & inbox")
@PreAuthorize("hasRole('ADMIN')")
public class NotificationRecoveryController {
    private final NotificationRecovery recovery;
    public NotificationRecoveryController(NotificationRecovery recovery){this.recovery=recovery;}
    public record Replay(String requestId,String reason){}
    @GetMapping("/api/operations/notification-failures")
    public List<Map<String,Object>> dead(){return recovery.dead();}
    @PostMapping("/api/operations/notification-failures/{id}/replay")
    public Map<String,Object> replay(@PathVariable long id,@AuthenticationPrincipal Jwt jwt,@RequestBody Replay request){
        String state=recovery.replay(id,Long.parseLong(jwt.getSubject()),request.requestId(),request.reason());
        return Map.of("id",id,"state",state);
    }
    @ExceptionHandler(IllegalArgumentException.class) @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
    public Map<String,String> invalid(){return Map.of("code","INVALID_REPLAY");}
    @ExceptionHandler({IllegalStateException.class,org.springframework.dao.DuplicateKeyException.class}) @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.CONFLICT)
    public Map<String,String> conflict(){return Map.of("code","REPLAY_CONFLICT");}
    @ExceptionHandler(org.springframework.dao.EmptyResultDataAccessException.class) @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.NOT_FOUND)
    public Map<String,String> missing(){return Map.of("code","NOT_FOUND");}
}
