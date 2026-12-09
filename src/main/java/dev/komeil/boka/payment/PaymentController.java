package dev.komeil.boka.payment;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import java.net.URI;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class PaymentController {
  private final CheckoutService checkout;

  public PaymentController(CheckoutService checkout) {
    this.checkout = checkout;
  }

  @PostMapping("/api/v1/reservations/{id}/checkout")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public ResponseEntity<CheckoutAccepted> create(
      @PathVariable UUID id,
      @Valid @RequestBody CheckoutRequest request,
      @Parameter(hidden = true) @RequestHeader HttpHeaders headers,
      Principal principal) {
    var keys = headers.get("Idempotency-Key");
    if (keys == null || keys.size() != 1)
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Exactly one Idempotency-Key header is required");
    var accepted = checkout.create(id, request.priceId(), keys.getFirst(), principal.getName());
    return ResponseEntity.accepted().location(URI.create(accepted.statusUrl())).body(accepted);
  }

  @GetMapping("/api/v1/payments/operations/{id}")
  public PaymentStatusResponse read(@PathVariable UUID id, Principal principal) {
    return checkout.read(id, principal.getName());
  }
}
