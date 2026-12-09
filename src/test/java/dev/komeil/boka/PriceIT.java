package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.reservation.*;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class PriceIT extends PaymentIntegrationTest {
  @Autowired ReservationConfirmationService confirmations;

  @Test
  void swaggerPriceExampleCreatesVersionAndAuthenticatedReadReturnsIt() throws Exception {
    var spec = json(get(port, "/v3/api-docs"));
    var example = spec.get("components").get("schemas").get("PriceRequest").get("properties");
    var slot = slot();
    var first =
        call(
            "POST",
            "/api/v1/slots/" + slot + "/prices",
            "admin",
            Map.of(
                "currency",
                example.get("currency").get("example").asString(),
                "amountMinor",
                example.get("amountMinor").get("example").asLong()));
    assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
    var second =
        call(
            "POST",
            "/api/v1/slots/" + slot + "/prices",
            "admin",
            Map.of("currency", "EUR", "amountMinor", 3000));
    assertThat(second.statusCode()).isEqualTo(201);
    assertThat(json(second).get("version").asInt()).isEqualTo(2);
    assertThat(json(first).get("id").asString()).isNotEqualTo(json(second).get("id").asString());
    var current = call("GET", "/api/v1/slots/" + slot + "/price", customer, null);
    assertThat(current.statusCode()).isEqualTo(200);
    assertThat(json(current).get("currency").asString()).isEqualTo("EUR");
    assertThat(json(current).get("taxMinor").asLong()).isZero();
    assertThat(json(current).get("ruleVersion").asString()).isEqualTo("sandbox.agent.v1");
    assertThat(
            spec.get("paths")
                .get("/api/v1/slots/{id}/prices")
                .get("post")
                .get("responses")
                .has("201"))
        .isTrue();
    assertThatThrownBy(
            () -> jdbc.update("UPDATE slot_prices SET amount_minor = 1 WHERE slot_id = ?", slot))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> jdbc.update("DELETE FROM slot_prices WHERE slot_id = ?", slot))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void rejectsUnauthorizedInvalidAndMissingPriceRequests() throws Exception {
    var slot = slot();
    var path = "/api/v1/slots/" + slot + "/prices";
    assertThat(
            call("POST", path, customer, Map.of("currency", "USD", "amountMinor", 100))
                .statusCode())
        .isEqualTo(403);
    assertThat(call("POST", path, null, Map.of("currency", "USD", "amountMinor", 100)).statusCode())
        .isEqualTo(401);
    assertThat(
            call("POST", path, "admin", Map.of("currency", "USD", "amountMinor", 49)).statusCode())
        .isEqualTo(400);
    assertThat(
            call("POST", path, "admin", Map.of("currency", "USD", "amountMinor", 2500.9))
                .statusCode())
        .isEqualTo(400);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM slot_prices WHERE slot_id = ?", Integer.class, slot))
        .isZero();
    assertThat(
            call("POST", path, "admin", Map.of("currency", "GBP", "amountMinor", 100)).statusCode())
        .isEqualTo(400);
    assertThat(call("GET", "/api/v1/slots/" + slot + "/price", customer, null).statusCode())
        .isEqualTo(404);
    assertThat(
            call(
                    "POST",
                    "/api/v1/slots/" + UUID.randomUUID() + "/prices",
                    "admin",
                    Map.of("currency", "USD", "amountMinor", 100))
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void concurrentPriceUpdatesGetDistinctOrderedVersions() throws Exception {
    var slot = slot();
    var barrier = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      Callable<Integer> create =
          () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return call(
                    "POST",
                    "/api/v1/slots/" + slot + "/prices",
                    "admin",
                    Map.of("currency", "USD", "amountMinor", 2500))
                .statusCode();
          };
      var a = threads.submit(create);
      var b = threads.submit(create);
      assertThat(a.get(15, TimeUnit.SECONDS)).isEqualTo(201);
      assertThat(b.get(15, TimeUnit.SECONDS)).isEqualTo(201);
    }
    assertThat(
            jdbc.queryForList(
                "SELECT version FROM slot_prices WHERE slot_id = ? ORDER BY version",
                Integer.class,
                slot))
        .containsExactly(1, 2);
  }

  @Test
  void earlierFreeConfirmationStillReplaysAfterFirstPriceIsAdded() throws Exception {
    var slot = slot();
    var reservation = hold(slot);
    var confirmed = asCustomer(() -> confirmations.confirm(reservation, customer));
    assertThat(
            call(
                    "POST",
                    "/api/v1/slots/" + slot + "/prices",
                    "admin",
                    Map.of("currency", "USD", "amountMinor", 2500))
                .statusCode())
        .isEqualTo(201);
    assertThat(asCustomer(() -> confirmations.confirm(reservation, customer))).isEqualTo(confirmed);
  }

  @Test
  void pricedReservationCannotUsePaymentFreeConfirmation() throws Exception {
    var slot = slot();
    var reservation = hold(slot);
    assertThat(
            call(
                    "POST",
                    "/api/v1/slots/" + slot + "/prices",
                    "admin",
                    Map.of("currency", "USD", "amountMinor", 2500))
                .statusCode())
        .isEqualTo(201);
    assertThatThrownBy(() -> asCustomer(() -> confirmations.confirm(reservation, customer)))
        .isInstanceOf(ReservationConflictException.class)
        .hasMessageContaining("verified payment");
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM reservations WHERE id = ?", String.class, reservation))
        .isEqualTo("HELD");
  }
}
