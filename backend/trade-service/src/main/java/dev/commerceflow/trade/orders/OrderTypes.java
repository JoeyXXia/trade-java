package dev.commerceflow.trade.orders;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import dev.commerceflow.trade.catalog.CatalogTypes.StringOnly;
import dev.commerceflow.trade.pricing.PricingTypes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
public final class OrderTypes {
 private OrderTypes(){}
 public static class Conflict extends RuntimeException{}
 public record Create(@Valid @NotNull PricingTypes.Request pricing,
   @NotBlank @Size(max=64) @JsonDeserialize(using=StringOnly.class) String receiver,
   @NotBlank @Size(max=500) @JsonDeserialize(using=StringOnly.class) String address){}
 public record View(String id,String state,String receiver,String address,String createdAt,PricingTypes.Price price){}
 public record Result(View order,boolean replayed){}
}
