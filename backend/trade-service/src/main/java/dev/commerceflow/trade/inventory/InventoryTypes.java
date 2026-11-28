package dev.commerceflow.trade.inventory;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import dev.commerceflow.trade.catalog.CatalogTypes.StringOnly;
import jakarta.validation.constraints.*;

public final class InventoryTypes {
    private InventoryTypes() {}
    public static class Invalid extends RuntimeException {}
    public static class Missing extends RuntimeException {}
    public static class Conflict extends RuntimeException {
        public final String code;
        public Conflict(String code) { this.code=code; }
    }
    static long unsigned(String value) {
        if(value==null || !value.matches("0|[1-9][0-9]{0,18}")) throw new Invalid();
        try {return Long.parseLong(value);} catch(NumberFormatException e){throw new Invalid();}
    }
    static String reason(String value) {
        if(value==null || value.isBlank() || value.length()>255) throw new Invalid();
        return value.strip();
    }
    static List<Line> canonical(List<Line> input) {
        if(input==null || input.isEmpty() || input.size()>50) throw new Invalid();
        var sorted=new TreeMap<Long,Line>();
        for(var line:input) {
            if(line==null || line.skuId()<=0 || line.quantity()<1 || line.quantity()>999 || sorted.putIfAbsent(line.skuId(),line)!=null) throw new Invalid();
        }
        return List.copyOf(sorted.values());
    }
    static String digest(long buyer,List<Line> lines) {
        StringBuilder value=new StringBuilder(Long.toString(buyer));
        for(var line:lines)value.append('|').append(line.skuId()).append(':').append(line.quantity());
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toString().getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    public record Initialize(@NotNull @JsonDeserialize(using=StringOnly.class) String physical,
                             @NotBlank @Size(max=255) @JsonDeserialize(using=StringOnly.class) String reason) {}
    public record Adjust(@NotNull @JsonDeserialize(using=StringOnly.class) String physical,
                         @NotNull @JsonDeserialize(using=StringOnly.class) String version,
                         @NotBlank @Size(max=255) @JsonDeserialize(using=StringOnly.class) String reason) {}
    public record StockView(String skuId,String physical,String reserved,String available,String version) {}
    public record Line(long skuId,int quantity) {}
    public record HeldLine(String skuId,int quantity,String state) {}
    public record Reservation(String orderId,String state,List<HeldLine> lines) {}
    public record Event(String id,String skuId,String orderId,String kind,String stockVersion,
                        String beforePhysical,String beforeReserved,String afterPhysical,String afterReserved,
                        String reason,String actorUserId,String traceId,String createdAt) {}
}
