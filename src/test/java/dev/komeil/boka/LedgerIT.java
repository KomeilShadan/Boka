package dev.komeil.boka;

import static dev.komeil.boka.accounting.LedgerService.Side.*;
import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.accounting.LedgerService;
import dev.komeil.boka.accounting.LedgerService.*;
import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class LedgerIT extends ApiIntegrationTest {
  @Autowired LedgerService ledger;
  @Autowired PlatformTransactionManager transactions;

  @Test
  void postsBothCurrenciesAndReplaysOneBusinessEffect() {
    var usd = posting(CurrencyCode.USD, 100, 100);
    var id = ledger.post(usd);
    assertThat(ledger.post(usd)).isEqualTo(id);
    assertThat(ledger.post(posting(CurrencyCode.EUR, 200, 200))).isNotEqualTo(id);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_lines WHERE journal_id = ?", Integer.class, id))
        .isEqualTo(2);
    assertThatThrownBy(
            () ->
                ledger.post(
                    new Posting(
                        usd.operationId(),
                        usd.effect(),
                        CurrencyCode.EUR,
                        usd.effectiveOn(),
                        usd.lines(),
                        null)))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void databaseRejectsUnbalancedCommitAndPostedMutation() {
    var before = jdbc.queryForObject("SELECT count(*) FROM gl_journals", Integer.class);
    assertThatThrownBy(() -> ledger.post(posting(CurrencyCode.USD, 100, 99)))
        .isInstanceOf(RuntimeException.class);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM gl_journals", Integer.class))
        .isEqualTo(before);
    var id = ledger.post(posting(CurrencyCode.USD, 100, 100));
    assertThatThrownBy(
            () -> jdbc.update("UPDATE gl_lines SET amount = 101 WHERE journal_id = ?", id))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() -> jdbc.update("DELETE FROM gl_journals WHERE id = ?", id))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "INSERT INTO gl_lines SELECT gen_random_uuid(), journal_id, account_id, side, amount FROM gl_lines WHERE journal_id = ?",
                    id))
        .isInstanceOf(DataAccessException.class);
  }

  @Test
  void directSqlCannotPostCrossCurrencyOrEmptyJournal() {
    var p = posting(CurrencyCode.USD, 100, 100);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> {
                          var id = UUID.randomUUID();
                          var period =
                              jdbc.queryForObject(
                                  "SELECT id FROM gl_periods WHERE currency = 'USD' AND starts_on <= (clock_timestamp() AT TIME ZONE 'UTC')::date AND ends_on > (clock_timestamp() AT TIME ZONE 'UTC')::date",
                                  UUID.class);
                          jdbc.update(
                              """
          INSERT INTO gl_journals(id,entity,currency,operation_id,effect,request_hash,rule_version,effective_on,period_id,status)
          VALUES (?, 'BOKA_SANDBOX','USD',?,'direct',?,'test',?,?, 'POSTED')
          """,
                              id,
                              UUID.randomUUID(),
                              "a".repeat(64),
                              p.effectiveOn(),
                              period);
                        }))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> {
                          var id = UUID.randomUUID();
                          var period =
                              jdbc.queryForObject(
                                  "SELECT id FROM gl_periods WHERE currency = 'USD' AND starts_on <= (clock_timestamp() AT TIME ZONE 'UTC')::date AND ends_on > (clock_timestamp() AT TIME ZONE 'UTC')::date",
                                  UUID.class);
                          jdbc.update(
                              """
                              INSERT INTO gl_journals(id,entity,currency,operation_id,effect,request_hash,rule_version,effective_on,period_id)
                              VALUES (?, 'BOKA_SANDBOX','USD',?,'direct',?,'test',?,?)
                              """,
                              id,
                              UUID.randomUUID(),
                              "b".repeat(64),
                              p.effectiveOn(),
                              period);
                          jdbc.update(
                              """
                              INSERT INTO gl_lines SELECT gen_random_uuid(), ?, id, 'DEBIT', 100
                              FROM gl_accounts WHERE currency = 'EUR' AND code = 'BANK'
                              """,
                              id);
                          jdbc.update(
                              """
                              INSERT INTO gl_lines SELECT gen_random_uuid(), ?, id, 'CREDIT', 100
                              FROM gl_accounts WHERE currency = 'USD' AND code = 'PROVIDER_PAYABLE'
                              """,
                              id);
                          jdbc.update("UPDATE gl_journals SET status = 'POSTED' WHERE id = ?", id);
                        }))
        .isInstanceOf(RuntimeException.class);
  }

  @Test
  void databaseProtectsHistoryFromTruncationAndAccountReclassification() {
    ledger.post(posting(CurrencyCode.USD, 100, 100));
    assertThatThrownBy(() -> jdbc.execute("TRUNCATE gl_lines"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(() -> jdbc.execute("TRUNCATE gl_journals CASCADE"))
        .isInstanceOf(DataAccessException.class);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE gl_accounts SET code = 'RENAMED_BANK' WHERE currency = 'USD' AND code = 'BANK'"))
        .isInstanceOf(DataAccessException.class);
  }

  @Test
  void databaseRejectsInactiveAndNotYetValidAccountsAtCommit() {
    var request = posting(CurrencyCode.USD, 100, 100);
    for (String change : List.of("active = false", "valid_from = '2999-01-01'")) {
      assertThatThrownBy(
              () ->
                  new TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            jdbc.update(
                                "UPDATE gl_accounts SET "
                                    + change
                                    + " WHERE currency = 'USD' AND code = 'PROVIDER_CLEARING'");
                            ledger.post(request);
                          }))
          .isInstanceOf(RuntimeException.class);
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_journals WHERE operation_id = ?",
                Integer.class,
                request.operationId()))
        .isZero();
  }

  @Test
  void concurrentDuplicateEffectsCommitOneJournal() throws Exception {
    var request = posting(CurrencyCode.USD, 300, 300);
    var ready = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var a =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return ledger.post(request);
              });
      var b =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return ledger.post(request);
              });
      assertThat(a.get(15, TimeUnit.SECONDS)).isEqualTo(b.get(15, TimeUnit.SECONDS));
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_journals WHERE operation_id = ?",
                Integer.class,
                request.operationId()))
        .isEqualTo(1);
  }

  private Posting posting(CurrencyCode currency, long debit, long credit) {
    return new Posting(
        UUID.randomUUID(),
        "payment.received",
        currency,
        jdbc.queryForObject("SELECT (clock_timestamp() AT TIME ZONE 'UTC')::date", LocalDate.class),
        List.of(
            new Line("PROVIDER_CLEARING", DEBIT, debit),
            new Line("PROVIDER_PAYABLE", CREDIT, credit)),
        null);
  }
}
