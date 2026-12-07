package dev.commerceflow.trade.payments;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import dev.commerceflow.trade.catalog.CatalogTypes.*;
public final class PaymentTypes {
 private PaymentTypes(){}
 public static class Invalid extends RuntimeException{}
 public static class Unauthorized extends RuntimeException{}
 public static class Unavailable extends RuntimeException{}
 public static class RemoteMissing extends RuntimeException{}
 public static class Conflict extends RuntimeException{public final String code;public Conflict(String code){this.code=code;}}
 public record Event(@JsonDeserialize(using=StringOnly.class) String eventId,
  @JsonDeserialize(using=IntegerOnly.class) Integer schemaVersion,@JsonDeserialize(using=StringOnly.class) String eventType,
  @JsonDeserialize(using=StringOnly.class) String intentId,@JsonDeserialize(using=StringOnly.class) String paymentId,
  @JsonDeserialize(using=StringOnly.class) String orderId,@JsonDeserialize(using=StringOnly.class) String amountCents,
  @JsonDeserialize(using=StringOnly.class) String currency,@JsonDeserialize(using=StringOnly.class) String paidAt){}
 public record Status(String orderId,String intentId,String state,String payableCents,String paymentId){}
 public record Prepared(long orderId,String intentId,String amountCents,String state){}
 public record Accepted(String orderId,String state,boolean replayed){}
}
