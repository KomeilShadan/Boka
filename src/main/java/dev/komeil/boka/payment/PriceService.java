package dev.komeil.boka.payment;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PriceService {
  private final JdbcTemplate jdbc;

  public PriceService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @PreAuthorize("hasRole('ADMIN') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public PriceResponse create(UUID slotId, PriceRequest request, String actor) {
    var actors =
        jdbc.query(
            "SELECT id FROM users WHERE username = ? AND enabled AND role = 'ADMIN' FOR SHARE",
            (row, index) -> row.getObject("id", UUID.class),
            actor);
    if (actors.isEmpty()) throw new AccessDeniedException("An enabled administrator is required");
    var slots =
        jdbc.query(
            "SELECT id FROM appointment_slots WHERE id = ? FOR UPDATE",
            (row, index) -> row.getObject("id", UUID.class),
            slotId);
    if (slots.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Slot not found");
    Boolean available =
        jdbc.queryForObject(
            """
        SELECT p.active AND s.starts_at > clock_timestamp() FROM appointment_slots s
        JOIN providers p ON p.id = s.provider_id WHERE s.id = ?
        """,
            Boolean.class,
            slotId);
    if (!Boolean.TRUE.equals(available))
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "A future slot with an active provider is required");
    jdbc.update(
        """
        INSERT INTO slot_prices(id, slot_id, version, currency, amount_minor, rule_version, created_by)
        SELECT ?, ?, coalesce(max(version), 0) + 1, ?, ?, 'sandbox.agent.v1', ? FROM slot_prices WHERE slot_id = ?
        """,
        UUID.randomUUID(),
        slotId,
        request.currency().name(),
        request.amountMinor(),
        actors.getFirst(),
        slotId);
    return current(slotId);
  }

  @PreAuthorize("isAuthenticated()")
  @Transactional(readOnly = true, timeout = 10)
  public PriceResponse read(UUID slotId) {
    return current(slotId);
  }

  private PriceResponse current(UUID slotId) {
    var prices =
        jdbc.query(
            """
        SELECT v.* FROM slot_prices v JOIN appointment_slots s ON s.id = v.slot_id
        JOIN providers p ON p.id = s.provider_id WHERE v.slot_id = ? AND p.active
        ORDER BY v.version DESC LIMIT 1
        """,
            (row, index) ->
                new PriceResponse(
                    row.getObject("id", UUID.class),
                    slotId,
                    row.getInt("version"),
                    CurrencyCode.valueOf(row.getString("currency")),
                    row.getLong("amount_minor"),
                    row.getString("rule_version"),
                    row.getLong("tax_minor"),
                    row.getLong("commission_minor")),
            slotId);
    if (prices.isEmpty())
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Slot price not found");
    return prices.getFirst();
  }
}
