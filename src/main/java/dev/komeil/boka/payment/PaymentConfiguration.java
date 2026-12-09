package dev.komeil.boka.payment;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentProperties.class)
class PaymentConfiguration {
  PaymentConfiguration(PaymentProperties properties, Environment environment) {
    if (properties.enabled()
        && environment.matchesProfiles("production")
        && (properties.stub() || !"https".equals(properties.returnUrl().getScheme())))
      throw new IllegalStateException(
          "Production payments require Stripe HTTPS and an HTTPS return URL");
  }
}
