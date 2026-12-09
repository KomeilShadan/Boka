package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.accounting.PeriodService;
import dev.komeil.boka.payment.PaymentWorker;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(
    properties = {
      "boka.testing.accounting-gate=true",
      "boka.payment.enabled=true",
      "boka.payment.account-id=acct_localstub",
      "boka.payment.api-key=sk_test_localstub",
      "boka.payment.webhook-secrets=whsec_localstubsecret",
      "boka.payment.stub=true",
      "boka.payment.base-url=http://127.0.0.1:9",
      "boka.payment.worker-enabled=false"
    })
class AccountingPaymentGateIT extends FinanceIntegrationTest {
  @Autowired PeriodService periods;
  @Autowired PaymentWorker worker;

  @Override
  @BeforeEach
  void cleanCatalog() {}

  @Test
  void unresolvedProviderOutcomeBlocksCloseAndUnsentCancellationReleasesTheGate() throws Exception {
    var fixture = fixture("USD");
    var accepted =
        call(
            "POST",
            "/api/v1/reservations/" + fixture.reservation() + "/checkout",
            "customer1",
            Map.of("priceId", fixture.price()),
            "Idempotency-Key",
            "pending-period");
    assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(202);
    var period = currentPeriod("USD");
    var request = prepare(period);
    assertThatThrownBy(() -> approve(request)).isInstanceOf(RuntimeException.class);
    assertThat(
            jdbc.queryForObject("SELECT status FROM gl_periods WHERE id = ?", String.class, period))
        .isEqualTo("OPEN");
    assertThat(
            call(
                    "POST",
                    "/api/v1/reservations/" + fixture.reservation() + "/cancel",
                    "customer1",
                    null,
                    "Idempotency-Key",
                    "cancel-unsent")
                .statusCode())
        .isEqualTo(200);
    worker.runOnce();
    approve(request);
    assertThat(
            jdbc.queryForObject("SELECT status FROM gl_periods WHERE id = ?", String.class, period))
        .isEqualTo("CLOSED");
  }

  @Test
  void closedPeriodRejectsCheckoutBeforeAnyExternalWorkCanCommit() throws Exception {
    approve(prepare(currentPeriod("EUR")));
    var fixture = fixture("EUR");
    assertThat(
            call(
                    "POST",
                    "/api/v1/reservations/" + fixture.reservation() + "/checkout",
                    "customer1",
                    Map.of("priceId", fixture.price()),
                    "Idempotency-Key",
                    "closed-period")
                .statusCode())
        .isEqualTo(503);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM payment_orders WHERE reservation_id = ?",
                Integer.class,
                fixture.reservation()))
        .isZero();
  }

  UUID prepare(UUID period) {
    var id = UUID.randomUUID();
    as(
        preparer,
        "FINANCE_PREPARER",
        () -> {
          periods.prepareClose(
              id, period, "Close test period", "Test provider outcomes checked", preparer);
          return null;
        });
    return id;
  }

  void approve(UUID id) {
    as(
        approver,
        "FINANCE_APPROVER",
        () -> {
          periods.approveClose(id, approver);
          return null;
        });
  }

  UUID currentPeriod(String currency) {
    return jdbc.queryForObject(
        "SELECT id FROM gl_periods WHERE currency = ? AND starts_on <= (clock_timestamp() AT TIME ZONE 'UTC')::date AND ends_on > (clock_timestamp() AT TIME ZONE 'UTC')::date",
        UUID.class,
        currency);
  }

  Fixture fixture(String currency) throws Exception {
    var provider = UUID.randomUUID();
    var slot = UUID.randomUUID();
    jdbc.update("INSERT INTO providers VALUES (?, 'Accounting gate provider', true)", provider);
    jdbc.update(
        "INSERT INTO appointment_slots VALUES (?, ?, '2030-01-02T10:00:00Z', '2030-01-02T10:30:00Z', clock_timestamp())",
        slot,
        provider);
    var price =
        call(
            "POST",
            "/api/v1/slots/" + slot + "/prices",
            "admin",
            Map.of("currency", currency, "amountMinor", 2500));
    assertThat(price.statusCode()).isEqualTo(201);
    var held =
        call(
            "POST",
            "/api/v1/reservations",
            "customer1",
            Map.of("slotId", slot),
            "Idempotency-Key",
            UUID.randomUUID().toString());
    assertThat(held.statusCode()).isEqualTo(201);
    return new Fixture(
        UUID.fromString(json(held).get("id").asString()),
        UUID.fromString(json(price).get("id").asString()));
  }

  record Fixture(UUID reservation, UUID price) {}
}
