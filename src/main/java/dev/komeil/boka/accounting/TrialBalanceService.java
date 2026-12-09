package dev.komeil.boka.accounting;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TrialBalanceService {
  private final JdbcTemplate jdbc;
  private final FinanceAccess access;

  public TrialBalanceService(JdbcTemplate jdbc, FinanceAccess access) {
    this.jdbc = jdbc;
    this.access = access;
  }

  @PreAuthorize("hasRole('FINANCE_READER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public Balance read(CurrencyCode currency, LocalDate from, LocalDate until, String actor) {
    access.require(actor, "FINANCE_READER");
    return snapshot(currency, from, until);
  }

  Balance snapshot(CurrencyCode currency, LocalDate from, LocalDate until) {
    if (currency == null || from == null || until == null || !until.isAfter(from))
      throw new IllegalArgumentException("A currency and ordered date interval are required");
    var rows =
        jdbc.query(
            """
        WITH movements AS (
          SELECT l.account_id,
            sum(CASE WHEN l.side = 'DEBIT' THEN l.amount::numeric ELSE 0 END) AS debits,
            sum(CASE WHEN l.side = 'CREDIT' THEN l.amount::numeric ELSE 0 END) AS credits
          FROM gl_journals j JOIN gl_lines l ON l.journal_id = j.id
          WHERE j.entity = 'BOKA_SANDBOX' AND j.currency = ? AND j.status = 'POSTED'
            AND j.effective_on >= ? AND j.effective_on < ? GROUP BY l.account_id
        )
        SELECT a.code, coalesce(m.debits, 0) AS debits, coalesce(m.credits, 0) AS credits
        FROM gl_accounts a LEFT JOIN movements m ON m.account_id = a.id
        WHERE a.entity = 'BOKA_SANDBOX' AND a.currency = ? ORDER BY a.code
        """,
            (row, index) ->
                new Row(
                    row.getString("code"),
                    row.getBigDecimal("debits"),
                    row.getBigDecimal("credits")),
            currency.name(),
            from,
            until,
            currency.name());
    return new Balance(currency, from, until, rows);
  }

  public record Row(String accountCode, BigDecimal debits, BigDecimal credits) {}

  public record Balance(CurrencyCode currency, LocalDate from, LocalDate until, List<Row> rows) {
    public Balance {
      rows = List.copyOf(rows);
    }

    public BigDecimal debits() {
      return rows.stream().map(Row::debits).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public BigDecimal credits() {
      return rows.stream().map(Row::credits).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
  }
}
