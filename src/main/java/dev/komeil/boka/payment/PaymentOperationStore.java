package dev.komeil.boka.payment;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
class PaymentOperationStore {
  private final JdbcTemplate jdbc;

  PaymentOperationStore(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public CheckoutOperation lock(UUID operationId) {
    var identity =
        jdbc.queryForObject(
            """
        SELECT r.slot_id, r.id AS reservation_id, o.id AS order_id FROM payment_attempts a
        JOIN payment_orders o ON o.id = a.order_id JOIN reservations r ON r.id = o.reservation_id WHERE a.id = ?
        """,
            (row, index) ->
                new Identity(
                    row.getObject("slot_id", UUID.class),
                    row.getObject("reservation_id", UUID.class),
                    row.getObject("order_id", UUID.class)),
            operationId);
    jdbc.queryForObject(
        "SELECT id FROM appointment_slots WHERE id = ? FOR UPDATE", UUID.class, identity.slotId());
    jdbc.queryForObject(
        "SELECT id FROM reservations WHERE id = ? FOR UPDATE",
        UUID.class,
        identity.reservationId());
    jdbc.queryForObject(
        "SELECT id FROM payment_orders WHERE id = ? FOR UPDATE", UUID.class, identity.orderId());
    jdbc.queryForObject(
        "SELECT id FROM payment_attempts WHERE id = ? FOR UPDATE", UUID.class, operationId);
    return load(operationId);
  }

  CheckoutOperation load(UUID id) {
    return jdbc.queryForObject(
        """
        SELECT a.*, o.reservation_id, o.currency, o.amount_minor, o.effective_on,
          r.slot_id, r.status AS reservation_status, r.expires_at, s.starts_at, p.active
        FROM payment_attempts a JOIN payment_orders o ON o.id = a.order_id
        JOIN reservations r ON r.id = o.reservation_id JOIN appointment_slots s ON s.id = r.slot_id
        JOIN providers p ON p.id = s.provider_id WHERE a.id = ?
        """,
        (row, index) ->
            new CheckoutOperation(
                id,
                row.getObject("order_id", UUID.class),
                row.getObject("reservation_id", UUID.class),
                row.getObject("slot_id", UUID.class),
                row.getString("provider_account"),
                row.getString("provider_key"),
                row.getString("api_version"),
                CurrencyCode.valueOf(row.getString("currency")),
                row.getLong("amount_minor"),
                row.getObject("effective_on", LocalDate.class),
                row.getString("provider_request"),
                row.getString("provider_session_id"),
                row.getString("status"),
                row.getString("reservation_status"),
                row.getTimestamp("expires_at").toInstant(),
                row.getTimestamp("starts_at").toInstant(),
                row.getBoolean("active")),
        id);
  }

  Instant now() {
    return jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
  }

  private record Identity(UUID slotId, UUID reservationId, UUID orderId) {}
}
