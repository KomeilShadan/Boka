package dev.komeil.boka.accounting;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PeriodService {
  private final JdbcTemplate jdbc;
  private final FinanceAccess access;
  private final TrialBalanceService balances;

  public PeriodService(JdbcTemplate jdbc, FinanceAccess access, TrialBalanceService balances) {
    this.jdbc = jdbc;
    this.access = access;
    this.balances = balances;
  }

  @PreAuthorize("hasRole('FINANCE_PREPARER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public void open(UUID id, CurrencyCode currency, LocalDate from, LocalDate until, String actor) {
    access.require(actor, "FINANCE_PREPARER");
    if (currency == null || from == null || until == null || !until.isAfter(from))
      throw new IllegalArgumentException("A currency and ordered date interval are required");
    jdbc.update(
        "INSERT INTO gl_periods(id, entity, currency, starts_on, ends_on) VALUES (?, 'BOKA_SANDBOX', ?, ?, ?)",
        id,
        currency.name(),
        from,
        until);
  }

  @PreAuthorize("hasRole('FINANCE_PREPARER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public void prepareClose(
      UUID requestId, UUID periodId, String reason, String evidence, String actor) {
    if (reason == null
        || reason.isBlank()
        || reason.length() > 500
        || evidence == null
        || evidence.isBlank()
        || evidence.length() > 2000)
      throw new IllegalArgumentException("Close reason and reconciliation evidence are required");
    var preparer = access.require(actor, "FINANCE_PREPARER");
    jdbc.update(
        """
        INSERT INTO gl_close_requests(id, period_id, reason, evidence, prepared_by)
        VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING
        """,
        requestId,
        periodId,
        reason,
        evidence,
        preparer);
    Boolean same =
        jdbc.queryForObject(
            """
        SELECT period_id = ? AND reason = ? AND evidence = ? AND prepared_by = ? FROM gl_close_requests WHERE id = ?
        """,
            Boolean.class,
            periodId,
            reason,
            evidence,
            preparer,
            requestId);
    if (!Boolean.TRUE.equals(same))
      throw new IllegalStateException("Close request already has different terms");
  }

  @PreAuthorize("hasRole('FINANCE_APPROVER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public void approveClose(UUID requestId, String actor) {
    var approver = access.require(actor, "FINANCE_APPROVER");
    var request =
        jdbc.queryForObject(
            "SELECT period_id, prepared_by, approved_by FROM gl_close_requests WHERE id = ? FOR UPDATE",
            (row, index) ->
                new Request(
                    row.getObject("period_id", UUID.class),
                    row.getObject("prepared_by", UUID.class),
                    row.getObject("approved_by", UUID.class)),
            requestId);
    if (approver.equals(request.preparer()))
      throw new AccessDeniedException("The preparer cannot approve this close");
    if (request.approver() != null) return;
    var period =
        jdbc.queryForObject(
            "SELECT currency, starts_on, ends_on FROM gl_periods WHERE id = ? AND status = 'OPEN' FOR UPDATE",
            (row, index) ->
                new Period(
                    CurrencyCode.valueOf(row.getString("currency")),
                    row.getObject("starts_on", LocalDate.class),
                    row.getObject("ends_on", LocalDate.class)),
            request.periodId());
    var balance = balances.snapshot(period.currency(), period.from(), period.until());
    jdbc.update(
        """
        UPDATE gl_close_requests SET approved_by = ?, approved_at = clock_timestamp(), trial_balance_hash = ?, debits = ?, credits = ? WHERE id = ?
        """,
        approver,
        jdbc.queryForObject(
            "SELECT gl_trial_balance_fingerprint(?)", String.class, request.periodId()),
        balance.debits(),
        balance.credits(),
        requestId);
    jdbc.update("UPDATE gl_periods SET status = 'CLOSED' WHERE id = ?", request.periodId());
  }

  private record Request(UUID periodId, UUID preparer, UUID approver) {}

  private record Period(CurrencyCode currency, LocalDate from, LocalDate until) {}
}
