package dev.komeil.boka.accounting;

import dev.komeil.boka.accounting.LedgerService.*;
import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReversalService {
  private final JdbcTemplate jdbc;
  private final LedgerService ledger;
  private final FinanceAccess access;

  public ReversalService(JdbcTemplate jdbc, LedgerService ledger, FinanceAccess access) {
    this.jdbc = jdbc;
    this.ledger = ledger;
    this.access = access;
  }

  @PreAuthorize("hasRole('FINANCE_PREPARER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public void prepare(
      UUID requestId, UUID originalId, LocalDate effectiveOn, String reason, String actor) {
    if (reason == null || reason.isBlank() || reason.length() > 500)
      throw new IllegalArgumentException("A reason of 1 to 500 characters is required");
    var preparer = access.require(actor, "FINANCE_PREPARER");
    var original =
        jdbc.queryForObject(
            "SELECT status = 'POSTED' AND reversal_of IS NULL FROM gl_journals WHERE id = ?",
            Boolean.class,
            originalId);
    if (!Boolean.TRUE.equals(original))
      throw new IllegalArgumentException("An original posted journal is required");
    jdbc.update(
        """
        INSERT INTO gl_reversal_requests(id, original_id, effective_on, reason, prepared_by)
        VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING
        """,
        requestId,
        originalId,
        effectiveOn,
        reason,
        preparer);
    Boolean same =
        jdbc.queryForObject(
            """
        SELECT original_id = ? AND effective_on = ? AND reason = ? AND prepared_by = ? AND cancelled_by IS NULL
        FROM gl_reversal_requests WHERE id = ?
        """,
            Boolean.class,
            originalId,
            effectiveOn,
            reason,
            preparer,
            requestId);
    if (!Boolean.TRUE.equals(same))
      throw new IllegalStateException("Reversal request already has different terms");
  }

  @PreAuthorize("hasRole('FINANCE_APPROVER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public UUID approve(UUID requestId, String actor) {
    var approver = access.require(actor, "FINANCE_APPROVER");
    var request =
        jdbc.queryForObject(
            """
        SELECT r.*, j.currency FROM gl_reversal_requests r JOIN gl_journals j ON j.id = r.original_id
        WHERE r.id = ? AND r.cancelled_by IS NULL FOR UPDATE OF r
        """,
            (row, index) ->
                new Request(
                    row.getObject("original_id", UUID.class),
                    row.getObject("prepared_by", UUID.class),
                    row.getObject("journal_id", UUID.class),
                    row.getObject("effective_on", LocalDate.class),
                    CurrencyCode.valueOf(row.getString("currency"))),
            requestId);
    if (approver.equals(request.preparer()))
      throw new AccessDeniedException("The preparer cannot approve this reversal");
    if (request.journalId() != null) return request.journalId();
    var lines =
        jdbc.query(
            """
        SELECT a.code, l.side, l.amount FROM gl_lines l JOIN gl_accounts a ON a.id = l.account_id
        WHERE l.journal_id = ? ORDER BY a.code, l.side, l.amount, l.id
        """,
            (row, index) ->
                new Line(
                    row.getString("code"),
                    "DEBIT".equals(row.getString("side")) ? Side.CREDIT : Side.DEBIT,
                    row.getLong("amount")),
            request.originalId());
    var id =
        ledger.post(
            new Posting(
                requestId,
                "journal.reversed",
                request.currency(),
                request.effectiveOn(),
                lines,
                request.originalId()));
    jdbc.update(
        """
        UPDATE gl_reversal_requests SET approved_by = ?, approved_at = clock_timestamp(), journal_id = ? WHERE id = ?
        """,
        approver,
        id,
        requestId);
    return id;
  }

  @PreAuthorize("hasRole('FINANCE_PREPARER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public void withdraw(UUID requestId, String reason, String actor) {
    if (reason == null || reason.isBlank() || reason.length() > 500)
      throw new IllegalArgumentException("A withdrawal reason of 1 to 500 characters is required");
    var preparer = access.require(actor, "FINANCE_PREPARER");
    int changed =
        jdbc.update(
            """
        UPDATE gl_reversal_requests SET cancelled_by = ?, cancelled_at = clock_timestamp(), cancellation_reason = ?
        WHERE id = ? AND prepared_by = ? AND approved_by IS NULL AND cancelled_by IS NULL
        """,
            preparer,
            reason,
            requestId,
            preparer);
    if (changed != 1)
      throw new IllegalStateException("Only the preparer can withdraw a pending request");
  }

  private record Request(
      UUID originalId,
      UUID preparer,
      UUID journalId,
      LocalDate effectiveOn,
      CurrencyCode currency) {}
}
