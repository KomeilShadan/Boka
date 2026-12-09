package dev.komeil.boka.accounting;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LedgerService {
  private static final String ENTITY = "BOKA_SANDBOX";
  private final JdbcTemplate jdbc;

  public LedgerService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional(timeout = 10)
  public UUID post(Posting posting) {
    String hash = fingerprint(posting);
    var previous = existing(posting, hash);
    if (previous != null) return previous;
    var period =
        jdbc.queryForObject(
            """
        SELECT id FROM gl_periods WHERE entity = ? AND currency = ?
          AND starts_on <= ? AND ends_on > ? AND status = 'OPEN' FOR SHARE
        """,
            UUID.class,
            ENTITY,
            posting.currency().name(),
            posting.effectiveOn(),
            posting.effectiveOn());
    var id = UUID.randomUUID();
    int inserted =
        jdbc.update(
            """
        INSERT INTO gl_journals(id, entity, currency, operation_id, effect, request_hash,
          rule_version, effective_on, period_id, reversal_of)
        VALUES (?, ?, ?, ?, ?, ?, 'sandbox.agent.v1', ?, ?, ?)
        ON CONFLICT (entity, operation_id, effect) DO NOTHING
        """,
            id,
            ENTITY,
            posting.currency().name(),
            posting.operationId(),
            posting.effect(),
            hash,
            posting.effectiveOn(),
            period,
            posting.reversalOf());
    if (inserted == 0) {
      return existing(posting, hash);
    }
    for (Line line : posting.lines()) {
      var account =
          jdbc.queryForObject(
              """
          SELECT id FROM gl_accounts WHERE entity = ? AND currency = ? AND code = ?
          """,
              UUID.class,
              ENTITY,
              posting.currency().name(),
              line.accountCode());
      jdbc.update(
          "INSERT INTO gl_lines VALUES (?, ?, ?, ?, ?)",
          UUID.randomUUID(),
          id,
          account,
          line.side().name(),
          line.minorUnits());
    }
    jdbc.update("UPDATE gl_journals SET status = 'POSTED' WHERE id = ?", id);
    return id;
  }

  private UUID existing(Posting posting, String hash) {
    var matches =
        jdbc.query(
            """
          SELECT id, request_hash, status FROM gl_journals
          WHERE entity = ? AND operation_id = ? AND effect = ?
          """,
            (row, index) -> {
              if (!hash.equals(row.getString("request_hash"))
                  || !"POSTED".equals(row.getString("status"))) {
                throw new IllegalStateException(
                    "Financial operation already has a different posting");
              }
              return row.getObject("id", UUID.class);
            },
            ENTITY,
            posting.operationId(),
            posting.effect());
    return matches.isEmpty() ? null : matches.getFirst();
  }

  private String fingerprint(Posting posting) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(posting.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  public record Posting(
      UUID operationId,
      String effect,
      Money.CurrencyCode currency,
      LocalDate effectiveOn,
      List<Line> lines,
      UUID reversalOf) {
    public Posting {
      java.util.Objects.requireNonNull(operationId);
      java.util.Objects.requireNonNull(currency);
      java.util.Objects.requireNonNull(effectiveOn);
      if (effect == null || effect.isBlank() || effect.length() > 80)
        throw new IllegalArgumentException("Invalid posting effect");
      lines = List.copyOf(lines);
      if (lines.size() < 2 || lines.size() > 100)
        throw new IllegalArgumentException("Posting requires 2 to 100 lines");
    }
  }

  public record Line(String accountCode, Side side, long minorUnits) {
    public Line {
      java.util.Objects.requireNonNull(accountCode);
      java.util.Objects.requireNonNull(side);
      if (minorUnits <= 0 || minorUnits > Money.MAX_MINOR_UNITS)
        throw new IllegalArgumentException("Invalid line amount");
    }
  }

  public enum Side {
    DEBIT,
    CREDIT
  }
}
