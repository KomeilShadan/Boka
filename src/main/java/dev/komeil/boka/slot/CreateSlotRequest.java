package dev.komeil.boka.slot;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;

public record CreateSlotRequest(
    @Schema(example = "2030-01-02T09:00:00Z") @NotNull OffsetDateTime startsAt,
    @Schema(example = "2030-01-02T09:30:00Z") @NotNull OffsetDateTime endsAt) {}
