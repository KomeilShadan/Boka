package dev.komeil.boka.payment;

import java.net.URI;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("boka.payment")
public record PaymentProperties(
    boolean enabled,
    String accountId,
    @DefaultValue("https://api.stripe.com") URI baseUrl,
    String apiKey,
    @DefaultValue("http://127.0.0.1:8080/swagger-ui/index.html") URI returnUrl,
    boolean stub,
    @DefaultValue("true") boolean workerEnabled,
    List<String> webhookSecrets) {
  public PaymentProperties {
    webhookSecrets = webhookSecrets == null ? List.of() : List.copyOf(webhookSecrets);
    if (enabled) {
      if (webhookSecrets.isEmpty()
          || webhookSecrets.size() > 3
          || webhookSecrets.stream()
              .anyMatch(s -> !s.startsWith("whsec_") || s.length() < 16 || s.length() > 200))
        throw new IllegalArgumentException("One to three webhook secrets are required");
      if (accountId == null || accountId.length() > 100 || !accountId.matches("acct_[A-Za-z0-9]+"))
        throw new IllegalArgumentException("An explicit sandbox provider account is required");
      if (apiKey == null || !apiKey.startsWith("sk_test_"))
        throw new IllegalArgumentException("A sandbox API key is required");
      if (baseUrl == null
          || baseUrl.getUserInfo() != null
          || baseUrl.getQuery() != null
          || baseUrl.getFragment() != null
          || !(baseUrl.getPath().isEmpty() || baseUrl.getPath().equals("/")))
        throw new IllegalArgumentException("Invalid provider base URL");
      boolean validBase =
          stub
              ? "http".equals(baseUrl.getScheme())
                  && "127.0.0.1".equals(baseUrl.getHost())
                  && baseUrl.getPort() > 0
              : "https".equals(baseUrl.getScheme())
                  && "api.stripe.com".equals(baseUrl.getHost())
                  && (baseUrl.getPort() == -1 || baseUrl.getPort() == 443);
      if (!validBase)
        throw new IllegalArgumentException("Use Stripe HTTPS or an explicit loopback stub");
      if (returnUrl == null
          || returnUrl.getHost() == null
          || returnUrl.getUserInfo() != null
          || returnUrl.toString().length() > 2000
          || !("https".equals(returnUrl.getScheme())
              || "http".equals(returnUrl.getScheme()) && "127.0.0.1".equals(returnUrl.getHost())))
        throw new IllegalArgumentException("Use an HTTPS or loopback return URL");
    }
  }

  @Override
  public String toString() {
    return "PaymentProperties[enabled="
        + enabled
        + ", accountId="
        + accountId
        + ", stub="
        + stub
        + "]";
  }
}
