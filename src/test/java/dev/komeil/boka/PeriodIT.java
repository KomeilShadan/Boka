package dev.komeil.boka;

import static dev.komeil.boka.accounting.LedgerService.Side.*;
import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.accounting.*;
import dev.komeil.boka.accounting.LedgerService.*;
import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class PeriodIT extends FinanceIntegrationTest {
  static final AtomicInteger YEAR = new AtomicInteger(2400);
  @Autowired PeriodService periods;
  @Autowired LedgerService ledger;
  @Autowired ReversalService reversals;
  @Autowired TrialBalanceService balances;
  @Autowired PlatformTransactionManager transactions;

  @Test
  void approvedCloseRecordsSnapshotAndRejectsBackdatedWritesButAllowsReplay() {
    var period = period(CurrencyCode.USD);
    var posting = posting(period, 100);
    var journal = ledger.post(posting);
    var request = closeRequest(period);
    approve(request);
    approve(request);
    assertThat(
            jdbc.queryForObject(
                "SELECT debits FROM gl_close_requests WHERE id = ?", Long.class, request))
        .isEqualTo(100);
    assertThat(
            jdbc.queryForObject(
                "SELECT trial_balance_hash FROM gl_close_requests WHERE id = ?",
                String.class,
                request))
        .hasSize(64);
    assertThat(ledger.post(posting)).isEqualTo(journal);
    assertThatThrownBy(() -> ledger.post(posting(period, 50))).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () -> jdbc.update("UPDATE gl_periods SET status = 'OPEN' WHERE id = ?", period.id()))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE gl_close_requests SET evidence = 'changed' WHERE id = ?", request))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void trialBalanceUsesExactAmountsAndSeparateAuthorizedCurrencies() {
    var usd = period(CurrencyCode.USD);
    ledger.post(posting(usd, 1234));
    var eur = new Period(UUID.randomUUID(), CurrencyCode.EUR, usd.from());
    open(eur);
    ledger.post(posting(eur, 3456));
    var reader = actor("FINANCE_READER");
    var balance =
        as(
            reader,
            "FINANCE_READER",
            () -> balances.read(CurrencyCode.USD, usd.from(), usd.until(), reader));
    assertThat(balance.debits()).isEqualByComparingTo("1234");
    assertThat(balance.credits()).isEqualByComparingTo("1234");
    assertThat(balance.rows()).hasSize(6);
    jdbc.update("UPDATE users SET enabled = false WHERE username = ?", reader);
    assertThatThrownBy(
            () ->
                as(
                    reader,
                    "FINANCE_READER",
                    () -> balances.read(CurrencyCode.USD, usd.from(), usd.until(), reader)))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void databaseRejectsUnapprovedCloseAndFalseSnapshot() {
    var period = period(CurrencyCode.USD);
    ledger.post(posting(period, 100));
    assertThatThrownBy(
            () -> jdbc.update("UPDATE gl_periods SET status = 'CLOSED' WHERE id = ?", period.id()))
        .isInstanceOf(RuntimeException.class);
    var request = closeRequest(period);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> {
                          jdbc.update(
                              """
          UPDATE gl_close_requests SET approved_by = (SELECT id FROM users WHERE username = ?),
            approved_at = clock_timestamp(), trial_balance_hash = ?, debits = 0, credits = 0 WHERE id = ?
          """,
                              approver,
                              "0".repeat(64),
                              request);
                          jdbc.update(
                              "UPDATE gl_periods SET status = 'CLOSED' WHERE id = ?", period.id());
                        }))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM gl_periods WHERE id = ?", String.class, period.id()))
        .isEqualTo("OPEN");
    jdbc.update("UPDATE users SET role = 'FINANCE_APPROVER' WHERE username = ?", preparer);
    assertThatThrownBy(
            () ->
                as(
                    preparer,
                    "FINANCE_APPROVER",
                    () -> {
                      periods.approveClose(request, preparer);
                      return null;
                    }))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  void closeRejectsPendingDraftAndCorrectionCanUseANewOpenPeriod() {
    var period = period(CurrencyCode.USD);
    var journal = ledger.post(posting(period, 100));
    var draft = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO gl_journals(id, entity, currency, operation_id, effect, request_hash, rule_version, effective_on, period_id)
        VALUES (?, 'BOKA_SANDBOX', 'USD', ?, 'draft', ?, 'test', ?, ?)
        """,
        draft,
        UUID.randomUUID(),
        "d".repeat(64),
        period.from(),
        period.id());
    var close = closeRequest(period);
    assertThatThrownBy(() -> approve(close)).isInstanceOf(RuntimeException.class);
    jdbc.update("DELETE FROM gl_journals WHERE id = ?", draft);
    approve(close);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
        INSERT INTO gl_journals(id, entity, currency, operation_id, effect, request_hash, rule_version, effective_on, period_id)
        VALUES (?, 'BOKA_SANDBOX', 'USD', ?, 'late-draft', ?, 'test', ?, ?)
        """,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "d".repeat(64),
                    period.from(),
                    period.id()))
        .isInstanceOf(RuntimeException.class);
    var next = period(CurrencyCode.USD);
    var request = UUID.randomUUID();
    as(
        preparer,
        "FINANCE_PREPARER",
        () -> {
          reversals.prepare(
              request, journal, next.from(), "Adjust closed period through open period", preparer);
          return null;
        });
    var reversal = as(approver, "FINANCE_APPROVER", () -> reversals.approve(request, approver));
    assertThat(
            jdbc.queryForObject(
                "SELECT period_id FROM gl_journals WHERE id = ?", UUID.class, reversal))
        .isEqualTo(next.id());
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "INSERT INTO gl_periods VALUES (?, 'BOKA_SANDBOX', 'USD', '2990-01-01', '2991-01-01', 'CLOSED')",
                    UUID.randomUUID()))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void closeWaitsForPostingAndIncludesItsCommit() throws Exception {
    var period = period(CurrencyCode.USD);
    var request = closeRequest(period);
    var posted = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var name = "period-close-" + UUID.randomUUID();
    try (var threads = Executors.newFixedThreadPool(2)) {
      var post =
          threads.submit(
              () ->
                  new TransactionTemplate(transactions)
                      .execute(
                          status -> {
                            var id = ledger.post(posting(period, 100));
                            posted.countDown();
                            await(release);
                            return id;
                          }));
      assertThat(posted.await(5, TimeUnit.SECONDS)).isTrue();
      var close =
          threads.submit(
              () ->
                  new TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            jdbc.queryForObject(
                                "SELECT set_config('application_name', ?, true)",
                                String.class,
                                name);
                            approve(request);
                          }));
      try {
        awaitDatabaseLock(name);
        assertThat(close.isDone()).isFalse();
      } finally {
        release.countDown();
      }
      post.get(15, TimeUnit.SECONDS);
      close.get(15, TimeUnit.SECONDS);
    } finally {
      release.countDown();
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT debits FROM gl_close_requests WHERE id = ?", Long.class, request))
        .isEqualTo(100);
  }

  @Test
  void committedClosePreventsAWaitingPostingFromEnteringThePeriod() throws Exception {
    var period = period(CurrencyCode.USD);
    var request = closeRequest(period);
    var closed = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var name = "period-post-" + UUID.randomUUID();
    var posting = posting(period, 100);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var close =
          threads.submit(
              () ->
                  new TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            approve(request);
                            closed.countDown();
                            await(release);
                          }));
      assertThat(closed.await(5, TimeUnit.SECONDS)).isTrue();
      var post =
          threads.submit(
              () ->
                  new TransactionTemplate(transactions)
                      .execute(
                          status -> {
                            jdbc.queryForObject(
                                "SELECT set_config('application_name', ?, true)",
                                String.class,
                                name);
                            return ledger.post(posting);
                          }));
      try {
        awaitDatabaseLock(name);
        assertThat(post.isDone()).isFalse();
      } finally {
        release.countDown();
      }
      close.get(15, TimeUnit.SECONDS);
      assertThatThrownBy(() -> post.get(15, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class);
    } finally {
      release.countDown();
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_journals WHERE operation_id = ?",
                Integer.class,
                posting.operationId()))
        .isZero();
  }

  Period period(CurrencyCode currency) {
    var period =
        new Period(UUID.randomUUID(), currency, LocalDate.of(YEAR.incrementAndGet(), 1, 1));
    open(period);
    return period;
  }

  void open(Period period) {
    as(
        preparer,
        "FINANCE_PREPARER",
        () -> {
          periods.open(period.id(), period.currency(), period.from(), period.until(), preparer);
          return null;
        });
  }

  UUID closeRequest(Period period) {
    var request = UUID.randomUUID();
    as(
        preparer,
        "FINANCE_PREPARER",
        () -> {
          periods.prepareClose(
              request,
              period.id(),
              "Close sandbox test period",
              "No external activity. Test journal totals checked.",
              preparer);
          return null;
        });
    return request;
  }

  void approve(UUID request) {
    as(
        approver,
        "FINANCE_APPROVER",
        () -> {
          periods.approveClose(request, approver);
          return null;
        });
  }

  Posting posting(Period period, long amount) {
    return new Posting(
        UUID.randomUUID(),
        "payment.received",
        period.currency(),
        period.from(),
        List.of(
            new Line("PROVIDER_CLEARING", DEBIT, amount),
            new Line("PROVIDER_PAYABLE", CREDIT, amount)),
        null);
  }

  void awaitDatabaseLock(String name) throws Exception {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (System.nanoTime() < deadline) {
      if (Boolean.TRUE.equals(
          jdbc.queryForObject(
              "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE application_name = ? AND wait_event_type = 'Lock')",
              Boolean.class,
              name))) return;
      Thread.sleep(10);
    }
    fail("Expected a PostgreSQL lock wait for " + name);
  }

  static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS))
        throw new IllegalStateException("Test coordination timed out");
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failure);
    }
  }

  record Period(UUID id, CurrencyCode currency, LocalDate from) {
    LocalDate until() {
      return from.plusYears(1);
    }
  }
}
