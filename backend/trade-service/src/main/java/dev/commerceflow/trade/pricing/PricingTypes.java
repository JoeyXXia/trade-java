package dev.commerceflow.trade.pricing;

import java.util.List;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import dev.commerceflow.trade.catalog.CatalogTypes.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

public final class PricingTypes {
    private PricingTypes(){}
    public static class Conflict extends RuntimeException {public final String code;public Conflict(String code){this.code=code;}}
    public record Campaign(@NotBlank @Size(max=128) String title,
        @NotNull @JsonDeserialize(using=StringOnly.class) String thresholdCents,
        @NotNull @JsonDeserialize(using=StringOnly.class) String discountCents,
        @NotNull @Min(1) @Max(1000000) @JsonDeserialize(using=IntegerOnly.class) Integer supply,
        @NotNull @JsonDeserialize(using=StringOnly.class) String expiresAt){}
    public record Item(@NotNull @JsonDeserialize(using=StringOnly.class) String skuId,
        @NotNull @Min(1) @Max(999) @JsonDeserialize(using=IntegerOnly.class) Integer quantity){}
    public record Request(@NotEmpty @Size(max=50) List<@Valid Item> items,
        @JsonDeserialize(using=StringOnly.class) String couponClaimId){}
    public record Claim(String id,String campaignId,String state){}
    public record Line(String skuId,String name,String unitPriceCents,int quantity,String productVersion){}
    public record Price(String subtotalCents,String discountCents,String shippingCents,String payableCents,String currency,List<Line> lines){}
}
