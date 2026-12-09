package dev.komeil.boka.reservation;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/reservations")
public class ReservationController {
  private static final String UUID_TEXT = "^[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$";

  private final ReservationCreationService creation;
  private final ReservationReadService reservations;
  private final ReservationCancellationRequestService cancellations;

  public ReservationController(
      ReservationCreationService creation,
      ReservationReadService reservations,
      ReservationCancellationRequestService cancellations) {
    this.creation = creation;
    this.reservations = reservations;
    this.cancellations = cancellations;
  }

  @PostMapping(
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<byte[]> create(
      @Parameter(hidden = true) @RequestHeader HttpHeaders headers,
      @Valid @RequestBody CreateHoldRequest request,
      Principal customer) {
    var key = idempotencyKey(headers);
    var result = creation.create(UUID.fromString(request.slotId()), key, customer.getName());
    return response(result);
  }

  @PostMapping(path = "/{id}/cancel", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<byte[]> cancel(
      @PathVariable @Pattern(regexp = UUID_TEXT) String id,
      @Parameter(hidden = true) @RequestHeader HttpHeaders headers,
      Principal customer) {
    return response(
        cancellations.cancel(UUID.fromString(id), idempotencyKey(headers), customer.getName()));
  }

  private String idempotencyKey(HttpHeaders headers) {
    var keys = headers.get("Idempotency-Key");
    if (keys == null || keys.size() != 1) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Exactly one Idempotency-Key header is required");
    }

    return keys.getFirst();
  }

  private ResponseEntity<byte[]> response(ReservationMutationResult result) {
    return ResponseEntity.status(result.statusCode())
        .contentType(MediaType.APPLICATION_JSON)
        .body(result.body().getBytes(StandardCharsets.UTF_8));
  }

  @GetMapping(path = "/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
  ReservationResponse read(
      @PathVariable @Pattern(regexp = UUID_TEXT) String id, Principal customer) {
    return reservations.read(UUID.fromString(id), customer.getName());
  }

  @ExceptionHandler(ReservationConflictException.class)
  ProblemDetail reservationConflict(ReservationConflictException exception) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
  }

  record CreateHoldRequest(
      @Schema(
              example = "11111111-1111-4111-8111-111111111111",
              description = "Use an available slot ID returned by slot creation or browsing.")
          @NotNull
          @Pattern(regexp = UUID_TEXT)
          String slotId) {}
}
