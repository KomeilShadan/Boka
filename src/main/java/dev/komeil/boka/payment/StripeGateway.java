package dev.komeil.boka.payment;

import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "boka.payment.enabled", havingValue = "true")
@Transactional(propagation = Propagation.NEVER)
public class StripeGateway {
  private final PaymentProperties properties;
  private final ObjectMapper mapper;
  private final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(2))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  public StripeGateway(PaymentProperties properties, ObjectMapper mapper) {
    this.properties = properties;
    this.mapper = mapper;
  }

  public Session create(CheckoutOperation operation) {
    verifyAccount(operation.account(), operation.apiVersion());
    var result =
        send(
            "/v1/checkout/sessions",
            operation.apiVersion(),
            operation.providerKey(),
            operation.requestBody());
    validateSession(result, operation);
    var id = text(result, "id");
    if (id.length() > 200 || !id.matches("cs_test_[A-Za-z0-9_]+"))
      throw new ProviderFailure("SESSION_ID_MISMATCH", false);
    var url = result.get("url") == null || result.get("url").isNull() ? null : text(result, "url");
    if (url != null) validateUrl(url);
    return new Session(id, url);
  }

  public VerifiedSession retrieve(CheckoutOperation operation, String sessionId) {
    if (sessionId == null
        || sessionId.length() > 200
        || !sessionId.matches("cs_test_[A-Za-z0-9_]+"))
      throw new ProviderFailure("INVALID_SESSION_ID", false);
    verifyAccount(operation.account(), operation.apiVersion());
    var data =
        send(
            "/v1/checkout/sessions/" + sessionId + "?expand%5B%5D=payment_intent",
            operation.apiVersion(),
            null,
            null);
    validateSession(data, operation);
    if (!text(data, "id").equals(sessionId)
        || operation.sessionId() != null && !operation.sessionId().equals(sessionId))
      throw new ProviderFailure("SESSION_ID_MISMATCH", false);
    var status = text(data, "status");
    var payment = text(data, "payment_status");
    boolean paid = status.equals("complete") && payment.equals("paid");
    String intentId = null;
    if (paid) {
      var intent = data.get("payment_intent");
      if (intent == null || !intent.isObject() || !text(intent, "status").equals("succeeded"))
        throw new ProviderFailure("PAYMENT_NOT_VERIFIED", true);
      intentId = text(intent, "id");
      if (!intentId.matches("pi_[A-Za-z0-9_]{1,190}")
          || intent.get("livemode") == null
          || !intent.get("livemode").isBoolean()
          || intent.get("livemode").asBoolean()
          || !text(intent, "currency")
              .equals(operation.currency().name().toLowerCase(java.util.Locale.ROOT))
          || intent.get("amount_received") == null
          || !intent.get("amount_received").isIntegralNumber()
          || !intent
              .get("amount_received")
              .bigIntegerValue()
              .equals(java.math.BigInteger.valueOf(operation.amountMinor()))
          || !text(intent.get("metadata"), "operation_id").equals(operation.id().toString())
          || !text(intent.get("metadata"), "order_id").equals(operation.orderId().toString()))
        throw new ProviderFailure("PAYMENT_BINDING_MISMATCH", false);
    }
    String url = data.get("url") == null || data.get("url").isNull() ? null : text(data, "url");
    if (url != null) validateUrl(url);
    return new VerifiedSession(sessionId, url, paid, status.equals("expired"), intentId);
  }

  public record VerifiedSession(
      String sessionId, String url, boolean paid, boolean expired, String intentId) {}

  public void verifyAccount(String expected, String version) {
    if (!text(send("/v1/account", version, null, null), "id").equals(expected))
      throw new ProviderFailure("ACCOUNT_MISMATCH", false);
  }

  JsonNode send(String path, String version, String key, String body) {
    var request =
        HttpRequest.newBuilder(properties.baseUrl().resolve(path))
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer " + properties.apiKey())
            .header("Stripe-Version", version);
    if (body != null)
      request
          .header("Content-Type", "application/x-www-form-urlencoded")
          .header("Idempotency-Key", key)
          .POST(HttpRequest.BodyPublishers.ofString(body));
    else request.GET();
    var exchange =
        client.sendAsync(
            request.build(),
            HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofString(), 65536));
    try {
      var response = exchange.get(5, TimeUnit.SECONDS);
      if (response.statusCode() < 200 || response.statusCode() >= 300)
        throw new ProviderFailure(
            "PROVIDER_HTTP_" + response.statusCode(),
            response.statusCode() >= 500
                || response.statusCode() == 429
                || response.statusCode() == 408);
      try {
        return mapper.readTree(response.body());
      } catch (RuntimeException failure) {
        throw new ProviderFailure("PROVIDER_INVALID_JSON", false);
      }
    } catch (InterruptedException failure) {
      exchange.cancel(true);
      Thread.currentThread().interrupt();
      throw new ProviderFailure("PROVIDER_INTERRUPTED", true);
    } catch (TimeoutException | ExecutionException failure) {
      exchange.cancel(true);
      throw new ProviderFailure("PROVIDER_UNAVAILABLE", true);
    }
  }

  void validateSession(JsonNode data, CheckoutOperation operation) {
    if (data.get("livemode") == null
        || !data.get("livemode").isBoolean()
        || data.get("livemode").asBoolean()
        || !text(data, "mode").equals("payment")
        || !text(data, "client_reference_id").equals(operation.id().toString())
        || !text(data.get("metadata"), "operation_id").equals(operation.id().toString())
        || !text(data.get("metadata"), "order_id").equals(operation.orderId().toString())
        || !text(data, "currency")
            .equals(operation.currency().name().toLowerCase(java.util.Locale.ROOT))
        || data.get("amount_total") == null
        || !data.get("amount_total").isIntegralNumber()
        || !data.get("amount_total")
            .bigIntegerValue()
            .equals(java.math.BigInteger.valueOf(operation.amountMinor())))
      throw new ProviderFailure("SESSION_BINDING_MISMATCH", false);
  }

  String text(JsonNode data, String field) {
    var value = data == null ? null : data.get(field);
    if (value == null || !value.isString())
      throw new ProviderFailure("PROVIDER_MISSING_FIELD", false);
    return value.asString();
  }

  private void validateUrl(String value) {
    try {
      var url = URI.create(value);
      boolean allowed =
          "https".equals(url.getScheme())
              && "checkout.stripe.com".equals(url.getHost())
              && (url.getPort() == -1 || url.getPort() == 443);
      if (properties.stub())
        allowed |=
            "http".equals(url.getScheme())
                && "127.0.0.1".equals(url.getHost())
                && url.getPort() == properties.baseUrl().getPort();
      if (!allowed || value.length() > 4096 || url.getUserInfo() != null)
        throw new IllegalArgumentException();
    } catch (IllegalArgumentException failure) {
      throw new ProviderFailure("UNSAFE_CHECKOUT_URL", false);
    }
  }

  @PreDestroy
  void close() {
    client.close();
  }

  public record Session(String id, String url) {}
}
