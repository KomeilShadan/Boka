package dev.komeil.boka.payment;

import io.swagger.v3.oas.annotations.Parameter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "boka.payment.enabled", havingValue = "true")
public class WebhookController {
  private final WebhookVerifier verifier;
  private final PaymentInboxService inbox;

  public WebhookController(WebhookVerifier verifier, PaymentInboxService inbox) {
    this.verifier = verifier;
    this.inbox = inbox;
  }

  @PostMapping("/api/v1/payments/webhooks/stripe")
  public Map<String, Boolean> receive(
      HttpServletRequest request, @Parameter(hidden = true) @RequestHeader HttpHeaders headers)
      throws IOException {
    var signatures = headers.get("Stripe-Signature");
    if (signatures == null || signatures.size() != 1)
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Exactly one Stripe-Signature header is required");
    var payload = request.getInputStream().readNBytes(65537);
    if (payload.length > 65536)
      throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Webhook exceeds 64 KB");
    verifier.verify(payload, signatures.getFirst());
    inbox.accept(payload);
    return Map.of("received", true);
  }
}
