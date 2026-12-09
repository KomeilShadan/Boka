package dev.komeil.boka;

import static dev.komeil.boka.accounting.LedgerService.Side.*;
import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.accounting.*;
import dev.komeil.boka.accounting.LedgerService.*;
import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ReversalIT extends FinanceIntegrationTest {
  @Autowired ReversalService reversals;
  @Autowired LedgerService ledger;
  @Autowired PlatformTransactionManager transactions;

  @Test
  void separateApprovalAppendsExactReversalAndReplaysIt() {
    var original = original();
    var request = prepare(original);
    var reversal = as(approver, "FINANCE_APPROVER", () -> reversals.approve(request, approver));
    assertThat(as(approver, "FINANCE_APPROVER", () -> reversals.approve(request, approver)))
        .isEqualTo(reversal);
    assertThat(
            jdbc.queryForObject(
                "SELECT reversal_of FROM gl_journals WHERE id = ?", UUID.class, reversal))
        .isEqualTo(original);
    assertThat(
            jdbc.queryForObject(
                """
        SELECT sum(CASE WHEN l.side = 'DEBIT' THEN l.amount ELSE -l.amount END)
        FROM gl_lines l WHERE l.journal_id IN (?, ?)
        """,
                Long.class,
                original,
                reversal))
        .isZero();
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE gl_reversal_requests SET reason = 'changed' WHERE id = ?", request))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(() -> prepare(original)).isInstanceOf(RuntimeException.class);
  }

  @Test
  void rejectsSelfApprovalEvenAfterRoleChangeAndDisabledApprover() {
    var request = prepare(original());
    jdbc.update("UPDATE users SET role = 'FINANCE_APPROVER' WHERE username = ?", preparer);
    assertThatThrownBy(
            () -> as(preparer, "FINANCE_APPROVER", () -> reversals.approve(request, preparer)))
        .isInstanceOf(AccessDeniedException.class);
    jdbc.update("UPDATE users SET enabled = false WHERE username = ?", approver);
    assertThatThrownBy(
            () -> as(approver, "FINANCE_APPROVER", () -> reversals.approve(request, approver)))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT journal_id IS NULL FROM gl_reversal_requests WHERE id = ?",
                Boolean.class,
                request))
        .isTrue();
  }

  @Test
  void concurrentApprovalsProduceOneReversal() throws Exception {
    var request = prepare(original());
    var barrier = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      Callable<UUID> approve =
          () -> {
            barrier.await(5, TimeUnit.SECONDS);
            return as(approver, "FINANCE_APPROVER", () -> reversals.approve(request, approver));
          };
      var a = threads.submit(approve);
      var b = threads.submit(approve);
      assertThat(a.get(15, TimeUnit.SECONDS)).isEqualTo(b.get(15, TimeUnit.SECONDS));
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_journals WHERE operation_id = ?", Integer.class, request))
        .isEqualTo(1);
  }

  @Test
  void databaseRejectsUnapprovedAndIncorrectReversalsAtomically() {
    var original = original();
    var request = prepare(original);
    var wrong =
        new Posting(
            request,
            "journal.reversed",
            CurrencyCode.USD,
            today(),
            List.of(
                new Line("PROVIDER_PAYABLE", DEBIT, 99), new Line("PROVIDER_CLEARING", CREDIT, 99)),
            original);
    assertThatThrownBy(() -> ledger.post(wrong)).isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> {
                          var id = ledger.post(wrong);
                          jdbc.update(
                              """
          UPDATE gl_reversal_requests SET approved_by = (SELECT id FROM users WHERE username = ?),
            approved_at = clock_timestamp(), journal_id = ? WHERE id = ?
          """,
                              approver,
                              id,
                              request);
                        }))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_journals WHERE operation_id = ?", Integer.class, request))
        .isZero();
  }

  @Test
  void databaseRejectsApprovalLinkedToUnrelatedJournal() {
    var original = original();
    var request = prepare(original);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    "UPDATE gl_reversal_requests SET cancelled_at = clock_timestamp(), cancellation_reason = 'missing actor' WHERE id = ?",
                    request))
        .isInstanceOf(RuntimeException.class);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
        UPDATE gl_reversal_requests SET approved_by = (SELECT id FROM users WHERE username = ?),
          approved_at = clock_timestamp(), journal_id = ? WHERE id = ?
        """,
                    approver,
                    original,
                    request))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            jdbc.queryForObject(
                "SELECT journal_id IS NULL FROM gl_reversal_requests WHERE id = ?",
                Boolean.class,
                request))
        .isTrue();
  }

  @Test
  void preparerCanWithdrawUnusableRequestAndPrepareValidReplacement() {
    var original = original();
    var invalid = UUID.randomUUID();
    as(
        preparer,
        "FINANCE_PREPARER",
        () -> {
          reversals.prepare(
              invalid, original, today().minusYears(1), "Incorrect effective date", preparer);
          return null;
        });
    assertThatThrownBy(
            () -> as(approver, "FINANCE_APPROVER", () -> reversals.approve(invalid, approver)))
        .isInstanceOf(RuntimeException.class);
    as(
        preparer,
        "FINANCE_PREPARER",
        () -> {
          reversals.withdraw(invalid, "Replace incorrect effective date", preparer);
          return null;
        });
    var replacement = prepare(original);
    assertThat(as(approver, "FINANCE_APPROVER", () -> reversals.approve(replacement, approver)))
        .isNotNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT cancellation_reason FROM gl_reversal_requests WHERE id = ?",
                String.class,
                invalid))
        .isEqualTo("Replace incorrect effective date");
  }

  UUID original() {
    return ledger.post(
        new Posting(
            UUID.randomUUID(),
            "payment.received",
            CurrencyCode.USD,
            today(),
            List.of(
                new Line("PROVIDER_CLEARING", DEBIT, 100),
                new Line("PROVIDER_PAYABLE", CREDIT, 100)),
            null));
  }

  UUID prepare(UUID original) {
    var id = UUID.randomUUID();
    as(
        preparer,
        "FINANCE_PREPARER",
        () -> {
          reversals.prepare(id, original, today(), "Correct duplicate source", preparer);
          return null;
        });
    return id;
  }
}
