package dev.komeil.boka.payment;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record CheckoutRequest(
    @NotNull
        @Schema(
            description = "The price ID returned by GET /api/v1/slots/{id}/price",
            example = "00000000-0000-4000-8000-000000000001")
        UUID priceId) {}
