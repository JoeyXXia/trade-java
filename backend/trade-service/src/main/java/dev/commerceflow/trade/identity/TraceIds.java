package dev.commerceflow.trade.identity;

import java.util.UUID;
import org.slf4j.MDC;

public final class TraceIds {
    private TraceIds() {}
    public static String safe(String input) {
        try { var id=UUID.fromString(input); if(id.toString().equals(input)) return input; }
        catch(IllegalArgumentException | NullPointerException ignored) { }
        return UUID.randomUUID().toString();
    }
    public static String current() {
        String id = MDC.get("traceId");
        return id == null ? UUID.randomUUID().toString() : id;
    }
}
