package dev.komeil.boka.payment;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.*;

public record PriceRequest(
    @NotNull @Schema(example = "USD") CurrencyCode currency,
    @Min(50)
        @Max(99999999)
        @Schema(example = "2500", description = "Exact minor units. USD 25.00 is 2500.")
        long amountMinor) {}
