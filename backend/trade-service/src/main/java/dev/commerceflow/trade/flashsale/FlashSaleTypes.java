package dev.commerceflow.trade.flashsale;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import dev.commerceflow.trade.catalog.CatalogTypes.IntegerOnly;
import dev.commerceflow.trade.catalog.CatalogTypes.StringOnly;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class FlashSaleTypes {
    private FlashSaleTypes() {}

    public record Create(@NotBlank @Size(max = 128) String title,
                         @NotNull @JsonDeserialize(using = StringOnly.class) String skuId,
                         @NotNull @JsonDeserialize(using = StringOnly.class) String salePriceCents,
                         @NotNull @Min(1) @JsonDeserialize(using = IntegerOnly.class) Integer totalQuantity,
                         @NotNull String startsAt, @NotNull String endsAt) {}

    public record Activity(String id, String title, String skuId, String salePriceCents, int totalQuantity,
                           int perUserLimit, String startsAt, String endsAt, String epoch, String window) {}

    public record Attempt(String id, String activityId, String state, int quantity, String salePriceCents,
                          String epoch, String createdAt) {}
}
