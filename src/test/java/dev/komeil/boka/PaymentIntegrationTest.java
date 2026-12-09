package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "boka.testing.payments=true")
abstract class PaymentIntegrationTest extends ApiIntegrationTest {
  @Autowired PasswordEncoder encoder;
  String customer;

  // Financial history retains foreign keys. These tests use isolated context and fresh actors.
  @Override
  @BeforeEach
  void cleanCatalog() {}

  @BeforeEach
  void paymentCustomer() {
    customer = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO users VALUES (?, ?, ?, 'CUSTOMER', true, clock_timestamp())",
        UUID.randomUUID(),
        customer,
        encoder.encode("integration-" + customer + "-password"));
  }

  UUID slot() throws Exception {
    var provider =
        call("POST", "/api/v1/providers", "admin", Map.of("displayName", "Payment test provider"));
    assertThat(provider.statusCode()).as(provider.body()).isEqualTo(201);
    var slot =
        call(
            "POST",
            "/api/v1/providers/" + json(provider).get("id").asString() + "/slots",
            "admin",
            Map.of("startsAt", "2030-01-02T10:00:00Z", "endsAt", "2030-01-02T10:30:00Z"));
    assertThat(slot.statusCode()).as(slot.body()).isEqualTo(201);
    return UUID.fromString(json(slot).get("id").asString());
  }

  UUID hold(UUID slot) throws Exception {
    var hold =
        call(
            "POST",
            "/api/v1/reservations",
            customer,
            Map.of("slotId", slot),
            "Idempotency-Key",
            UUID.randomUUID().toString());
    assertThat(hold.statusCode()).as(hold.body()).isEqualTo(201);
    return UUID.fromString(json(hold).get("id").asString());
  }

  Fixture fixture() throws Exception {
    var slot = slot();
    var price =
        call(
            "POST",
            "/api/v1/slots/" + slot + "/prices",
            "admin",
            Map.of("currency", "USD", "amountMinor", 2500));
    assertThat(price.statusCode()).as(price.body()).isEqualTo(201);
    return new Fixture(slot, hold(slot), UUID.fromString(json(price).get("id").asString()));
  }

  java.net.http.HttpResponse<String> checkout(Fixture fixture, String key) throws Exception {
    return call(
        "POST",
        "/api/v1/reservations/" + fixture.reservation() + "/checkout",
        customer,
        Map.of("priceId", fixture.price()),
        "Idempotency-Key",
        key);
  }

  record Fixture(UUID slot, UUID reservation, UUID price) {}

  <T> T asCustomer(Supplier<T> action) {
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        UsernamePasswordAuthenticationToken.authenticated(
            customer, "unused", List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER"))));
    SecurityContextHolder.setContext(context);
    try {
      return action.get();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }
}
