package dev.komeil.boka.payment;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PaymentConfigurationTest {
  @Test
  void productionProfileRejectsLocalStubActivation() {
    new ApplicationContextRunner()
        .withUserConfiguration(PaymentConfiguration.class)
        .withPropertyValues(
            "spring.profiles.active=production",
            "boka.payment.enabled=true",
            "boka.payment.account-id=acct_localstub",
            "boka.payment.api-key=sk_test_localstub",
            "boka.payment.webhook-secrets=whsec_localstubsecret",
            "boka.payment.stub=true",
            "boka.payment.base-url=http://127.0.0.1:9090")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .hasRootCauseMessage(
                      "Production payments require Stripe HTTPS and an HTTPS return URL");
            });
  }

  @Test
  void liveKeysAndCredentialBearingProviderUrlsCannotActivate() {
    assertThatThrownBy(
            () ->
                new PaymentProperties(
                    true,
                    "acct_localstub",
                    URI.create("https://api.stripe.com"),
                    "sk_live_example",
                    URI.create("https://example.test/return"),
                    false,
                    false,
                    java.util.List.of("whsec_localstubsecret")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new PaymentProperties(
                    true,
                    "acct_localstub",
                    URI.create("https://key@api.stripe.com"),
                    "sk_test_localstub",
                    URI.create("https://example.test/return"),
                    false,
                    false,
                    java.util.List.of("whsec_localstubsecret")))
        .isInstanceOf(IllegalArgumentException.class);
    var safe =
        new PaymentProperties(
            true,
            "acct_localstub",
            URI.create("http://127.0.0.1:9090"),
            "sk_test_localstub",
            URI.create("http://127.0.0.1:8080/return"),
            true,
            false,
            java.util.List.of("whsec_localstubsecret"));
    assertThat(safe.toString()).doesNotContain("sk_test_localstub");
  }
}
