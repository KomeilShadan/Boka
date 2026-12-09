package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(
    properties = {
      "boka.payment.enabled=true",
      "boka.payment.account-id=acct_localstub",
      "boka.payment.api-key=sk_test_localstub",
      "boka.payment.stub=true",
      "boka.payment.base-url=http://127.0.0.1:9",
      "boka.payment.worker-enabled=false",
      "boka.payment.webhook-secrets=whsec_localstubsecret"
    })
class CheckoutIT extends PaymentIntegrationTest {
  @Test
  void acceptsOneOperationAndPreservesSnapshotAndReplayAfterPriceChange() throws Exception {
    var fixture = fixture();
    var first = checkout(fixture, "checkout-1");
    assertThat(first.statusCode()).as(first.body()).isEqualTo(202);
    var operation = json(first).get("operationId").asString();
    assertThat(first.headers().firstValue("Location"))
        .hasValue("/api/v1/payments/operations/" + operation);
    var read = call("GET", "/api/v1/payments/operations/" + operation, customer, null);
    assertThat(read.statusCode()).isEqualTo(200);
    assertThat(json(read).get("status").asString()).isEqualTo("CREATED");
    assertThat(json(read).get("amountMinor").asLong()).isEqualTo(2500);
    assertThat(json(read).get("checkoutUrl").isNull()).isTrue();
    assertThat(
            call(
                    "POST",
                    "/api/v1/slots/" + fixture.slot() + "/prices",
                    "admin",
                    Map.of("currency", "EUR", "amountMinor", 3000))
                .statusCode())
        .isEqualTo(201);
    assertThat(checkout(fixture, "checkout-1").body()).isEqualTo(first.body());
    assertThat(checkout(fixture, "checkout-2").body()).isEqualTo(first.body());
    assertThat(
            jdbc.queryForObject(
                "SELECT currency FROM payment_orders WHERE reservation_id = ?",
                String.class,
                fixture.reservation()))
        .isEqualTo("USD");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM durable_work WHERE operation_id = ?",
                Integer.class,
                UUID.fromString(operation)))
        .isEqualTo(1);
    var spec = json(get(port, "/v3/api-docs"));
    var route = spec.get("paths").get("/api/v1/reservations/{id}/checkout").get("post");
    assertThat(route.get("responses").has("202")).isTrue();
    assertThat(route.get("parameters").toString()).contains("Idempotency-Key", "required");
  }

  @Test
  void concurrentKeyReuseForDifferentReservationsRollsBackTheLoser() throws Exception {
    var first = fixture();
    var second = fixture();
    var barrier = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var a =
          threads.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return checkout(first, "raced-key").statusCode();
              });
      var b =
          threads.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return checkout(second, "raced-key").statusCode();
              });
      assertThat(java.util.List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(202, 409);
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payment_orders WHERE reservation_id IN (?, ?)",
                Integer.class,
                first.reservation(),
                second.reservation()))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payment_checkout_requests WHERE actor_id = (SELECT id FROM users WHERE username = ?)",
                Integer.class,
                customer))
        .isEqualTo(1);
  }

  @Test
  void orderTermsAndReplaySurviveCancellationWithoutAllowingSnapshotEdits() throws Exception {
    var fixture = fixture();
    var accepted = checkout(fixture, "accepted-before-cancel");
    assertThat(accepted.statusCode()).isEqualTo(202);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE payment_orders SET amount_minor = 2600 WHERE reservation_id = ?",
                    fixture.reservation()))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            call(
                    "POST",
                    "/api/v1/reservations/" + fixture.reservation() + "/cancel",
                    customer,
                    null,
                    "Idempotency-Key",
                    "cancel-checkout")
                .statusCode())
        .isEqualTo(200);
    assertThat(checkout(fixture, "accepted-before-cancel").body()).isEqualTo(accepted.body());
    var other = fixture();
    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
        INSERT INTO payment_orders(id, reservation_id, customer_id, provider_id, price_id, currency,
          amount_minor, rule_version, tax_minor, commission_minor, effective_on)
        SELECT ?, r.id, r.customer_id, s.provider_id, ?, 'USD', 2500, 'sandbox.agent.v1', 0, 0,
          (clock_timestamp() AT TIME ZONE 'UTC')::date
        FROM reservations r JOIN appointment_slots s ON s.id = r.slot_id WHERE r.id = ?
        """,
                    UUID.randomUUID(),
                    fixture.price(),
                    other.reservation()))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void hidesHostedUrlAfterSlotStartEvenWhenHoldDeadlineIsLater() throws Exception {
    var fixture = fixture();
    var accepted = checkout(fixture, "url-cutoff");
    var operation = UUID.fromString(json(accepted).get("operationId").asString());
    jdbc.update(
        "UPDATE payment_attempts SET status = 'PENDING', checkout_url = 'https://checkout.stripe.com/c/pay/example' WHERE id = ?",
        operation);
    var path = "/api/v1/payments/operations/" + operation;
    assertThat(json(call("GET", path, customer, null)).get("checkoutUrl").asString())
        .startsWith("https://checkout.stripe.com/");
    jdbc.update(
        "UPDATE appointment_slots SET starts_at = clock_timestamp() - interval '1 minute', ends_at = clock_timestamp() + interval '29 minutes' WHERE id = ?",
        fixture.slot());
    assertThat(json(call("GET", path, customer, null)).get("checkoutUrl").isNull()).isTrue();
  }

  @Test
  void concurrentDifferentTransportKeysCannotCreateTwoCharges() throws Exception {
    var fixture = fixture();
    var barrier = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      Callable<String> create =
          () -> {
            barrier.await(5, TimeUnit.SECONDS);
            var result = checkout(fixture, UUID.randomUUID().toString());
            assertThat(result.statusCode()).as(result.body()).isEqualTo(202);
            return json(result).get("operationId").asString();
          };
      var a = threads.submit(create);
      var b = threads.submit(create);
      assertThat(a.get(15, TimeUnit.SECONDS)).isEqualTo(b.get(15, TimeUnit.SECONDS));
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payment_orders WHERE reservation_id = ?",
                Integer.class,
                fixture.reservation()))
        .isEqualTo(1);
  }

  @Test
  void protectsOwnershipAndRejectsMissingDuplicateOrReusedKeys() throws Exception {
    var fixture = fixture();
    var path = "/api/v1/reservations/" + fixture.reservation() + "/checkout";
    var body = Map.of("priceId", fixture.price());
    assertThat(call("POST", path, customer, body).statusCode()).isEqualTo(400);
    assertThat(
            call("POST", path, customer, body, "Idempotency-Key", "one", "Idempotency-Key", "two")
                .statusCode())
        .isEqualTo(400);
    assertThat(call("POST", path, customer, body, "Idempotency-Key", "invalid key").statusCode())
        .isEqualTo(400);
    assertThat(call("POST", path, "customer1", body, "Idempotency-Key", "foreign").statusCode())
        .isEqualTo(404);
    assertThat(checkout(fixture, "same-key").statusCode()).isEqualTo(202);
    var second = fixture();
    assertThat(checkout(second, "same-key").statusCode()).isEqualTo(409);
    var operation = json(checkout(fixture, "same-key")).get("operationId").asString();
    assertThat(
            call("GET", "/api/v1/payments/operations/" + operation, "customer1", null).statusCode())
        .isEqualTo(404);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payment_orders WHERE reservation_id = ?",
                Integer.class,
                second.reservation()))
        .isZero();
  }

  @Test
  void rejectsStaleAcceptedPriceAndExpiredHoldWithoutCreatingWork() throws Exception {
    var fixture = fixture();
    assertThat(
            call(
                    "POST",
                    "/api/v1/slots/" + fixture.slot() + "/prices",
                    "admin",
                    Map.of("currency", "EUR", "amountMinor", 3000))
                .statusCode())
        .isEqualTo(201);
    assertThat(checkout(fixture, "stale-price").statusCode()).isEqualTo(409);
    var current = call("GET", "/api/v1/slots/" + fixture.slot() + "/price", customer, null);
    jdbc.update(
        "UPDATE reservations SET created_at = clock_timestamp() - interval '10 minutes', expires_at = clock_timestamp() - interval '1 minute' WHERE id = ?",
        fixture.reservation());
    var expired =
        new Fixture(
            fixture.slot(),
            fixture.reservation(),
            UUID.fromString(json(current).get("id").asString()));
    assertThat(checkout(expired, "expired").statusCode()).isEqualTo(409);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payment_orders WHERE reservation_id = ?",
                Integer.class,
                fixture.reservation()))
        .isZero();
  }

  @Test
  void workInsertionFailureRollsBackOrderAttemptAndRequest() throws Exception {
    var fixture = fixture();
    jdbc.execute(
        "ALTER TABLE durable_work ADD CONSTRAINT test_reject_checkout_work CHECK (kind <> 'CHECKOUT') NOT VALID");
    try {
      assertThat(checkout(fixture, "rollback").statusCode()).isEqualTo(500);
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM payment_orders WHERE reservation_id = ?",
                  Integer.class,
                  fixture.reservation()))
          .isZero();
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM payment_checkout_requests WHERE reservation_id = ?",
                  Integer.class,
                  fixture.reservation()))
          .isZero();
    } finally {
      jdbc.execute("ALTER TABLE durable_work DROP CONSTRAINT test_reject_checkout_work");
    }
    assertThat(checkout(fixture, "rollback").statusCode()).isEqualTo(202);
  }
}
