package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.payment.PaymentWorker;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

class PaidBookingIT extends PaymentIntegrationTest {
  static final StripeStub STUB = new StripeStub();

  @DynamicPropertySource
  static void provider(DynamicPropertyRegistry registry) {
    STUB.properties(registry);
  }

  @AfterAll
  static void stopStub() {
    STUB.close();
  }

  @Autowired PaymentWorker worker;

  @BeforeEach
  void isolateWorker() {
    jdbc.update(
        "UPDATE durable_work SET status = 'MANUAL', lease_until = NULL WHERE status IN ('READY', 'RUNNING')");
    STUB.resetFailures();
  }

  @Test
  void verifiedFullPaymentPostsOneReceiptAndConfirmsWithConcurrentEvents() throws Exception {
    var started = start();
    STUB.pay(started.session());
    var first = event(started, "evt_" + UUID.randomUUID().toString().replace("-", ""));
    assertThat(send(first).statusCode()).isEqualTo(200);
    assertThat(send(first).statusCode()).isEqualTo(200);
    assertThat(
            send(event(started, "evt_" + UUID.randomUUID().toString().replace("-", "")))
                .statusCode())
        .isEqualTo(200);
    var barrier = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var a =
          threads.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return worker.runOnce();
              });
      var b =
          threads.submit(
              () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return worker.runOnce();
              });
      assertThat(a.get(15, TimeUnit.SECONDS)).isTrue();
      assertThat(b.get(15, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(reservationStatus(started)).isEqualTo("CONFIRMED");
    assertThat(journals(started)).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payment_inbox WHERE operation_id = ?",
                Integer.class,
                started.operation()))
        .isEqualTo(2);
    var status =
        json(call("GET", "/api/v1/payments/operations/" + started.operation(), customer, null));
    assertThat(status.get("status").asString()).isEqualTo("SUCCEEDED");
    assertThat(status.get("disposition").asString()).isEqualTo("BOOKED");
    var api =
        json(get(port, "/v3/api-docs"))
            .get("paths")
            .get("/api/v1/payments/webhooks/stripe")
            .get("post");
    assertThat(api.get("security").size()).isZero();
    assertThat(api.get("parameters").toString()).contains("Stripe-Signature");
  }

  @Test
  void eurFundingUsesItsOwnExactJournal() throws Exception {
    var fixture = fixture();
    var price =
        call(
            "POST",
            "/api/v1/slots/" + fixture.slot() + "/prices",
            "admin",
            Map.of("currency", "EUR", "amountMinor", 2000));
    var accepted =
        checkout(
            new Fixture(
                fixture.slot(),
                fixture.reservation(),
                UUID.fromString(json(price).get("id").asString())),
            "eur-checkout");
    assertThat(accepted.statusCode()).isEqualTo(202);
    var operation = UUID.fromString(json(accepted).get("operationId").asString());
    worker.runOnce();
    var session =
        jdbc.queryForObject(
            "SELECT provider_session_id FROM payment_attempts WHERE id = ?",
            String.class,
            operation);
    STUB.pay(session);
    var started = new Started(fixture, operation, session);
    assertThat(
            send(event(started, "evt_eur_" + UUID.randomUUID().toString().replace("-", "")))
                .statusCode())
        .isEqualTo(200);
    worker.runOnce();
    assertThat(
            jdbc.queryForObject(
                "SELECT currency FROM gl_journals WHERE operation_id = ?", String.class, operation))
        .isEqualTo("EUR");
    assertThat(reservationStatus(started)).isEqualTo("CONFIRMED");
  }

  @Test
  void callbackBeforeCheckoutResponseCannotBeDowngradedByTheOlderResponse() throws Exception {
    var fixture = fixture();
    var accepted = checkout(fixture, "callback-before-response");
    var operation = UUID.fromString(json(accepted).get("operationId").asString());
    STUB.pauseNext.set(true);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var creation = executor.submit(() -> worker.runOnce());
      assertThat(STUB.received.await(5, TimeUnit.SECONDS)).isTrue();
      var session = STUB.sessionId("boka.checkout." + operation);
      STUB.pay(session);
      var started = new Started(fixture, operation, session);
      assertThat(
              send(event(started, "evt_early_" + UUID.randomUUID().toString().replace("-", "")))
                  .statusCode())
          .isEqualTo(200);
      worker.runOnce();
      STUB.release.countDown();
      creation.get(10, TimeUnit.SECONDS);
      assertThat(reservationStatus(started)).isEqualTo("CONFIRMED");
      assertThat(journals(started)).isEqualTo(1);
      assertThat(
              jdbc.queryForObject(
                  "SELECT status FROM payment_attempts WHERE id = ?", String.class, operation))
          .isEqualTo("SUCCEEDED");
    } finally {
      STUB.release.countDown();
    }
  }

  @Test
  void olderUnpaidReadCannotUndoTheLaterExpiredRead() throws Exception {
    var started = start();
    assertThat(
            send(event(started, "evt_open_" + UUID.randomUUID().toString().replace("-", "")))
                .statusCode())
        .isEqualTo(200);
    STUB.received = new CountDownLatch(1);
    STUB.release = new CountDownLatch(1);
    STUB.pauseReadNext.set(true);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var older = executor.submit(() -> worker.runOnce());
      assertThat(STUB.received.await(5, TimeUnit.SECONDS)).isTrue();
      STUB.change(started.session(), "status", "expired");
      assertThat(
              send(event(started, "evt_expired_" + UUID.randomUUID().toString().replace("-", "")))
                  .statusCode())
          .isEqualTo(200);
      worker.runOnce();
      STUB.release.countDown();
      older.get(10, TimeUnit.SECONDS);
    } finally {
      STUB.release.countDown();
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM payment_attempts WHERE id = ?",
                String.class,
                started.operation()))
        .isEqualTo("CANCELLED");
    assertThat(journals(started)).isZero();
  }

  @Test
  void staleEventAndLaterUnpaidSnapshotCannotErasePostedSuccess() throws Exception {
    var started = start();
    var old = event(started, "evt_old_" + UUID.randomUUID().toString().replace("-", ""));
    STUB.pay(started.session());
    assertThat(send(old).statusCode()).isEqualTo(200);
    worker.runOnce();
    assertThat(reservationStatus(started)).isEqualTo("CONFIRMED");
    STUB.change(started.session(), "status", "open");
    STUB.change(started.session(), "payment_status", "unpaid");
    assertThat(
            send(event(started, "evt_after_" + UUID.randomUUID().toString().replace("-", "")))
                .statusCode())
        .isEqualTo(200);
    worker.runOnce();
    assertThat(journals(started)).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM payment_attempts WHERE id = ?",
                String.class,
                started.operation()))
        .isEqualTo("SUCCEEDED");
  }

  @Test
  void latePaidEventCreatesRefundObligationWithoutTakingReplacementHold() throws Exception {
    var started = start();
    STUB.pay(started.session());
    expire(started);
    var replacement =
        call(
            "POST",
            "/api/v1/reservations",
            "customer1",
            Map.of("slotId", started.fixture().slot()),
            "Idempotency-Key",
            UUID.randomUUID().toString());
    assertThat(replacement.statusCode()).as(replacement.body()).isEqualTo(201);
    assertThat(
            send(event(started, "evt_late_" + UUID.randomUUID().toString().replace("-", "")))
                .statusCode())
        .isEqualTo(200);
    worker.runOnce();
    assertThat(reservationStatus(started)).isEqualTo("EXPIRED");
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM reservations WHERE id = ?",
                String.class,
                UUID.fromString(json(replacement).get("id").asString())))
        .isEqualTo("HELD");
    assertThat(
            jdbc.queryForObject(
                "SELECT disposition FROM payment_orders WHERE reservation_id = ?",
                String.class,
                started.fixture().reservation()))
        .isEqualTo("REFUND_DUE");
    assertThat(journals(started)).isEqualTo(1);
  }

  @Test
  void failureAfterJournalBeforeConfirmationRollsBackAllLocalEffectsAndReplays() throws Exception {
    var started = start();
    STUB.pay(started.session());
    assertThat(
            send(event(started, "evt_rollback_" + UUID.randomUUID().toString().replace("-", "")))
                .statusCode())
        .isEqualTo(200);
    jdbc.execute(
        "ALTER TABLE reservations ADD CONSTRAINT test_reject_paid_confirmation CHECK (status <> 'CONFIRMED') NOT VALID");
    try {
      worker.runOnce();
      assertThat(journals(started)).isZero();
      assertThat(reservationStatus(started)).isEqualTo("HELD");
      assertThat(
              jdbc.queryForObject(
                  "SELECT status FROM payment_attempts WHERE id = ?",
                  String.class,
                  started.operation()))
          .isEqualTo("PENDING");
    } finally {
      jdbc.execute("ALTER TABLE reservations DROP CONSTRAINT test_reject_paid_confirmation");
    }
    jdbc.update(
        "UPDATE durable_work SET due_at = clock_timestamp() - interval '1 second' WHERE kind = 'INBOX' AND operation_id IN (SELECT id FROM payment_inbox WHERE operation_id = ?)",
        started.operation());
    worker.runOnce();
    assertThat(journals(started)).isEqualTo(1);
    assertThat(reservationStatus(started)).isEqualTo("CONFIRMED");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"amount", "currency", "mode", "account", "intent_amount", "intent_currency"})
  void mismatchedProviderEvidenceCannotFundOrConfirm(String mismatch) throws Exception {
    var started = start();
    STUB.pay(started.session());
    switch (mismatch) {
      case "amount" -> STUB.change(started.session(), "amount_total", 9999);
      case "currency" -> STUB.change(started.session(), "currency", "eur");
      case "mode" -> STUB.change(started.session(), "livemode", true);
      case "account" -> STUB.account.set("acct_wrong");
      case "intent_amount" -> STUB.changeIntent(started.session(), "amount_received", 1);
      case "intent_currency" -> STUB.changeIntent(started.session(), "currency", "eur");
    }
    assertThat(
            send(event(started, "evt_mismatch_" + UUID.randomUUID().toString().replace("-", "")))
                .statusCode())
        .isEqualTo(200);
    worker.runOnce();
    assertThat(journals(started)).isZero();
    assertThat(reservationStatus(started)).isEqualTo("HELD");
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM payment_attempts WHERE id = ?",
                String.class,
                started.operation()))
        .isEqualTo("MANUAL");
  }

  @Test
  void rawSignatureDeadlineAndSizeChecksRunBeforeDurableReceipt() throws Exception {
    var started = start();
    var valid = event(started, "evt_signature_" + UUID.randomUUID().toString().replace("-", ""));
    long before = jdbc.queryForObject("SELECT count(*) FROM payment_inbox", Long.class);
    assertThat(
            request(
                    port,
                    "POST",
                    "/api/v1/payments/webhooks/stripe",
                    null,
                    null,
                    new String(valid.payload(), StandardCharsets.UTF_8) + " ",
                    "Stripe-Signature",
                    valid.signature())
                .statusCode())
        .isEqualTo(400);
    assertThat(
            send(STUB.event(started.session(), "evt_stale", NOW.minusSeconds(301).getEpochSecond()))
                .statusCode())
        .isEqualTo(400);
    assertThat(
            request(
                    port,
                    "POST",
                    "/api/v1/payments/webhooks/stripe",
                    null,
                    null,
                    "x".repeat(65537),
                    "Stripe-Signature",
                    valid.signature())
                .statusCode())
        .isEqualTo(413);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_inbox", Long.class))
        .isEqualTo(before);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE reservations SET status = 'CONFIRMED', updated_at = clock_timestamp() WHERE id = ?",
                    started.fixture().reservation()))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE payment_attempts SET status = 'SUCCEEDED', verified_at = clock_timestamp(), provider_intent_id = 'pi_fake' WHERE id = ?",
                    started.operation()))
        .isInstanceOf(RuntimeException.class);
  }

  Started start() throws Exception {
    var fixture = fixture();
    var response = checkout(fixture, UUID.randomUUID().toString());
    assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
    var operation = UUID.fromString(json(response).get("operationId").asString());
    assertThat(worker.runOnce()).isTrue();
    return new Started(
        fixture,
        operation,
        jdbc.queryForObject(
            "SELECT provider_session_id FROM payment_attempts WHERE id = ?",
            String.class,
            operation));
  }

  StripeStub.Event event(Started started, String id) {
    return STUB.event(started.session(), id, NOW.getEpochSecond());
  }

  java.net.http.HttpResponse<String> send(StripeStub.Event event) throws Exception {
    return request(
        port,
        "POST",
        "/api/v1/payments/webhooks/stripe",
        null,
        null,
        new String(event.payload(), StandardCharsets.UTF_8),
        "Stripe-Signature",
        event.signature());
  }

  String reservationStatus(Started started) {
    return jdbc.queryForObject(
        "SELECT status FROM reservations WHERE id = ?",
        String.class,
        started.fixture().reservation());
  }

  int journals(Started started) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM gl_journals WHERE operation_id = ?",
        Integer.class,
        started.operation());
  }

  void expire(Started started) {
    jdbc.update(
        "UPDATE reservations SET created_at = clock_timestamp() - interval '10 minutes', expires_at = clock_timestamp() - interval '1 minute' WHERE id = ?",
        started.fixture().reservation());
  }

  record Started(Fixture fixture, UUID operation, String session) {}
}
