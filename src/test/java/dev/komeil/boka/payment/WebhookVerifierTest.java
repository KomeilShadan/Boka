package dev.komeil.boka.payment;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class WebhookVerifierTest {
  static final long NOW = 1893456000;
  static final byte[] BODY = "{\"message\":\"é\"}".getBytes(StandardCharsets.UTF_8);

  @Test
  void acceptsEitherRotationSecretOverExactUtf8Bytes() throws Exception {
    var verifier = verifier();
    assertThatCode(() -> verifier.verify(BODY, sign(BODY, NOW, "whsec_previoussecret")))
        .doesNotThrowAnyException();
    assertThatCode(() -> verifier.verify(BODY, sign(BODY, NOW, "whsec_currentsecret")))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsFutureReplayDuplicateTimestampAndChangedBody() throws Exception {
    var verifier = verifier();
    assertThatThrownBy(() -> verifier.verify(BODY, sign(BODY, NOW + 301, "whsec_currentsecret")))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(
            () -> verifier.verify(BODY, sign(BODY, NOW, "whsec_currentsecret") + ",t=" + NOW))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(
            () ->
                verifier.verify(
                    "{}".getBytes(StandardCharsets.UTF_8), sign(BODY, NOW, "whsec_currentsecret")))
        .isInstanceOf(ResponseStatusException.class);
  }

  WebhookVerifier verifier() {
    var properties =
        new PaymentProperties(
            true,
            "acct_localstub",
            URI.create("http://127.0.0.1:9090"),
            "sk_test_localstub",
            URI.create("http://127.0.0.1:8080/return"),
            true,
            false,
            List.of("whsec_previoussecret", "whsec_currentsecret"));
    return new WebhookVerifier(properties, Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
  }

  String sign(byte[] body, long timestamp, String secret) throws Exception {
    var mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
    return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(body));
  }
}
