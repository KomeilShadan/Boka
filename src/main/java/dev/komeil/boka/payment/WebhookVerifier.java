package dev.komeil.boka.payment;

import com.stripe.exception.SignatureVerificationException;
import com.stripe.net.Webhook;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Clock;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@ConditionalOnProperty(name = "boka.payment.enabled", havingValue = "true")
class WebhookVerifier {
  private final PaymentProperties properties;
  private final Clock clock;

  WebhookVerifier(PaymentProperties properties, Clock clock) {
    this.properties = properties;
    this.clock = clock;
  }

  void verify(byte[] payload, String header) {
    if (header == null || header.length() > 2048) throw invalid();
    String timestamp = null;
    var signatures = new ArrayList<String>();
    try {
      var parts = header.split(",");
      if (parts.length > 16) throw invalid();
      for (String part : parts) {
        var pair = part.trim().split("=", 2);
        if (pair.length != 2) throw invalid();
        if (pair[0].equals("t")) {
          if (timestamp != null) throw invalid();
          timestamp = pair[1];
        }
        if (pair[0].equals("v1")) {
          if (!pair[1].matches("[0-9a-fA-F]{64}")) throw invalid();
          signatures.add("v1=" + pair[1].toLowerCase(Locale.ROOT));
        }
      }
      long sent = Long.parseLong(timestamp);
      long now = clock.instant().getEpochSecond();
      if (!Long.toString(sent).equals(timestamp)
          || sent < now - 300
          || sent > now + 300
          || signatures.isEmpty()) throw invalid();
      var text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(payload))
              .toString();
      var normalizedHeader = "t=" + timestamp + "," + String.join(",", signatures);
      boolean valid = false;
      for (String secret : properties.webhookSecrets()) {
        try {
          valid |= Webhook.Signature.verifyHeader(text, normalizedHeader, secret, 300, clock);
        } catch (SignatureVerificationException ignored) {
        }
      }
      if (!valid) throw invalid();
    } catch (IllegalArgumentException | CharacterCodingException failure) {
      throw invalid();
    }
  }

  private ResponseStatusException invalid() {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid webhook signature");
  }
}
