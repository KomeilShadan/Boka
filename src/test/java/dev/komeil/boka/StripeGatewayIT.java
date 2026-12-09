package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.payment.*;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class StripeGatewayIT extends PaymentIntegrationTest {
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
  @Autowired StripeGateway gateway;
  @Autowired PlatformTransactionManager transactions;

  @BeforeEach
  void isolateWorker() {
    jdbc.update(
        "UPDATE durable_work SET status = 'MANUAL', lease_until = NULL WHERE status IN ('READY', 'RUNNING')");
    STUB.resetFailures();
  }

  @Test
  void createsBoundedHostedCheckoutOutsideDatabaseTransaction() throws Exception {
    var operation = accept();
    assertThat(worker.runOnce()).isTrue();
    var status = call("GET", "/api/v1/payments/operations/" + operation, customer, null);
    assertThat(json(status).get("status").asString()).isEqualTo("PENDING");
    assertThat(json(status).get("checkoutUrl").asString()).startsWith(STUB.baseUrl());
    assertThat(STUB.body("boka.checkout." + operation))
        .contains(
            "unit_amount%5D=2500",
            "payment_method_types%5B0%5D=card", "metadata%5Boperation_id%5D=" + operation);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        s -> gateway.verifyAccount("acct_localstub", "2026-11-18.endive")))
        .isInstanceOf(IllegalTransactionStateException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM durable_work WHERE operation_id = ?", String.class, operation))
        .isEqualTo("DONE");
  }

  @Test
  void providerAcceptanceBeforeTimeoutReplaysSameKeyAndParameters() throws Exception {
    var operation = accept();
    int before = STUB.creations();
    STUB.timeoutNext.set(true);
    worker.runOnce();
    assertThat(status(operation)).isEqualTo("UNKNOWN");
    var original =
        jdbc.queryForObject(
            "SELECT provider_request FROM payment_attempts WHERE id = ?", String.class, operation);
    ready(operation);
    worker.runOnce();
    assertThat(status(operation)).isEqualTo("PENDING");
    assertThat(STUB.creations()).isEqualTo(before + 1);
    assertThat(STUB.body("boka.checkout." + operation)).isEqualTo(original);
  }

  @Test
  void responseHeadersDoNotRemoveTheBodyDeadline() throws Exception {
    var operation = accept();
    int before = STUB.creations();
    STUB.stallBodyNext.set(true);
    long started = System.nanoTime();
    worker.runOnce();
    assertThat(java.time.Duration.ofNanos(System.nanoTime() - started))
        .isLessThan(java.time.Duration.ofSeconds(8));
    assertThat(status(operation)).isEqualTo("UNKNOWN");
    ready(operation);
    worker.runOnce();
    assertThat(status(operation)).isEqualTo("PENDING");
    assertThat(STUB.creations()).isEqualTo(before + 1);
  }

  @Test
  void staleLeaseCannotPublishResponseAndRetryReusesProviderObject() throws Exception {
    var operation = accept();
    int before = STUB.creations();
    STUB.pauseNext.set(true);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var pending = executor.submit(() -> worker.runOnce());
      assertThat(STUB.received.await(5, TimeUnit.SECONDS)).isTrue();
      jdbc.update(
          "UPDATE durable_work SET lease_until = clock_timestamp() - interval '1 second' WHERE operation_id = ?",
          operation);
      STUB.release.countDown();
      pending.get(10, TimeUnit.SECONDS);
    } finally {
      STUB.release.countDown();
    }
    assertThat(status(operation)).isEqualTo("UNKNOWN");
    worker.runOnce();
    assertThat(status(operation)).isEqualTo("PENDING");
    assertThat(STUB.creations()).isEqualTo(before + 1);
  }

  @Test
  void wrongAccountStopsBeforeCreatingCheckoutAndOversizedBodyStaysUnknown() throws Exception {
    var operation = accept();
    int before = STUB.creations();
    STUB.account.set("acct_wrong");
    worker.runOnce();
    assertThat(status(operation)).isEqualTo("MANUAL");
    assertThat(STUB.creations()).isEqualTo(before);
    STUB.account.set("acct_localstub");
    var other = accept();
    STUB.oversizedNext.set(true);
    worker.runOnce();
    assertThat(status(other)).isEqualTo("UNKNOWN");
    ready(other);
    worker.runOnce();
    assertThat(status(other)).isEqualTo("PENDING");
  }

  @Test
  void cancelledHoldBeforeFirstSendCreatesNoProviderObject() throws Exception {
    var fixture = fixture();
    var accepted = checkout(fixture, "cancel-before-send");
    var operation = UUID.fromString(json(accepted).get("operationId").asString());
    int before = STUB.creations();
    assertThat(
            call(
                    "POST",
                    "/api/v1/reservations/" + fixture.reservation() + "/cancel",
                    customer,
                    null,
                    "Idempotency-Key",
                    "before-send")
                .statusCode())
        .isEqualTo(200);
    worker.runOnce();
    assertThat(status(operation)).isEqualTo("CANCELLED");
    assertThat(STUB.creations()).isEqualTo(before);
  }

  UUID accept() throws Exception {
    var accepted = checkout(fixture(), UUID.randomUUID().toString());
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
    return UUID.fromString(json(accepted).get("operationId").asString());
  }

  String status(UUID operation) {
    return jdbc.queryForObject(
        "SELECT status FROM payment_attempts WHERE id = ?", String.class, operation);
  }

  void ready(UUID operation) {
    jdbc.update(
        "UPDATE durable_work SET due_at = clock_timestamp() - interval '1 second' WHERE operation_id = ?",
        operation);
  }
}
