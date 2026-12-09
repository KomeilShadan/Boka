package dev.komeil.boka.provider;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreateProviderRequest(
    @Schema(example = "Demo provider") @NotBlank @Size(max = 120) String displayName) {
  public CreateProviderRequest {
    if (displayName != null) displayName = displayName.strip();
  }
}
