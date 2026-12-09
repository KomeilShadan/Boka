package dev.komeil.boka.payment;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import dev.komeil.boka.reservation.IdempotencyKey;
import dev.komeil.boka.work.DurableWorkService;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class CheckoutService {
  private final JdbcTemplate jdbc;
  private final DurableWorkService work;
  private final PaymentProperties properties;

  public CheckoutService(JdbcTemplate jdbc, DurableWorkService work, PaymentProperties properties) {
    this.jdbc = jdbc;
    this.work = work;
    this.properties = properties;
  }

  @PreAuthorize("hasRole('CUSTOMER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public CheckoutAccepted create(UUID reservationId, UUID priceId, String key, String actor) {
    var customer = customer(actor);
    try {
      new IdempotencyKey(key);
    } catch (IllegalArgumentException failure) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, failure.getMessage());
    }
    var owned =
        jdbc.query(
            "SELECT slot_id FROM reservations WHERE id = ? AND customer_id = ?",
            (row, index) -> row.getObject("slot_id", UUID.class),
            reservationId,
            customer);
    if (owned.isEmpty()) throw missing();
    var replay = request(customer, key, reservationId, priceId);
    if (replay != null) return replay;
    if (!properties.enabled())
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Sandbox payments are disabled");
    jdbc.queryForObject(
        "SELECT id FROM appointment_slots WHERE id = ? FOR UPDATE", UUID.class, owned.getFirst());
    var held =
        jdbc.queryForObject(
            """
        SELECT r.status, r.expires_at, s.starts_at, s.provider_id, p.active FROM reservations r
        JOIN appointment_slots s ON s.id = r.slot_id JOIN providers p ON p.id = s.provider_id
        WHERE r.id = ? AND r.customer_id = ? FOR UPDATE OF r
        """,
            (row, index) ->
                new Hold(
                    row.getString("status"),
                    row.getTimestamp("expires_at").toInstant(),
                    row.getTimestamp("starts_at").toInstant(),
                    row.getObject("provider_id", UUID.class),
                    row.getBoolean("active")),
            reservationId,
            customer);
    var orders =
        jdbc.query(
            """
        SELECT o.price_id, a.id FROM payment_orders o JOIN payment_attempts a ON a.order_id = o.id
        WHERE o.reservation_id = ? FOR UPDATE OF o, a
        """,
            (row, index) ->
                new Existing(
                    row.getObject("price_id", UUID.class), row.getObject("id", UUID.class)),
            reservationId);
    UUID operation;
    if (!orders.isEmpty()) {
      var order = orders.getFirst();
      if (!order.priceId().equals(priceId))
        throw conflict("The order already has accepted price terms");
      operation = order.operationId();
    } else {
      var now =
          jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
      if (!held.status().equals("HELD")
          || !now.isBefore(held.expiresAt())
          || !now.isBefore(held.startsAt())
          || !held.providerActive())
        throw conflict("A valid owned hold with an active provider is required");
      var prices =
          jdbc.query(
              "SELECT * FROM slot_prices WHERE slot_id = ? ORDER BY version DESC LIMIT 1",
              (row, index) ->
                  new PriceResponse(
                      row.getObject("id", UUID.class),
                      owned.getFirst(),
                      row.getInt("version"),
                      CurrencyCode.valueOf(row.getString("currency")),
                      row.getLong("amount_minor"),
                      row.getString("rule_version"),
                      row.getLong("tax_minor"),
                      row.getLong("commission_minor")),
              owned.getFirst());
      if (prices.isEmpty() || !prices.getFirst().id().equals(priceId))
        throw conflict("Read and accept the current slot price");
      var price = prices.getFirst();
      var orderId = UUID.randomUUID();
      operation = UUID.randomUUID();
      jdbc.update(
          """
          INSERT INTO payment_orders(id, reservation_id, customer_id, provider_id, price_id, currency,
            amount_minor, rule_version, tax_minor, commission_minor, effective_on)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
          """,
          orderId,
          reservationId,
          customer,
          held.providerId(),
          price.id(),
          price.currency().name(),
          price.amountMinor(),
          price.ruleVersion(),
          price.taxMinor(),
          price.commissionMinor(),
          now.atZone(ZoneOffset.UTC).toLocalDate());
      jdbc.update(
          """
          INSERT INTO payment_attempts(id, order_id, provider_account, api_version, provider_key)
          VALUES (?, ?, ?, '2026-11-18.endive', ?)
          """,
          operation,
          orderId,
          properties.accountId(),
          "boka.checkout." + operation);
      var periods =
          jdbc.query(
              """
          SELECT id FROM gl_periods WHERE entity = 'BOKA_SANDBOX' AND currency = ? AND status = 'OPEN'
            AND starts_on <= ? AND ends_on > ? FOR SHARE
          """,
              (row, index) -> row.getObject("id", UUID.class),
              price.currency().name(),
              now.atZone(ZoneOffset.UTC).toLocalDate(),
              now.atZone(ZoneOffset.UTC).toLocalDate());
      if (periods.isEmpty())
        throw new ResponseStatusException(
            HttpStatus.SERVICE_UNAVAILABLE, "Accounting period is unavailable");
      work.enqueue(operation, "CHECKOUT");
      work.enqueueAt(operation, "RECONCILE", now.plusSeconds(60));
      work.enqueueAt(operation, "EXPIRE", held.expiresAt().isBefore(held.startsAt()) ? held.expiresAt() : held.startsAt());
      jdbc.update(
          "UPDATE durable_work SET retry_until = least(retry_until, clock_timestamp() + interval '23 hours') WHERE operation_id = ? AND kind = 'CHECKOUT'",
          operation);
    }
    jdbc.update(
        """
        INSERT INTO payment_checkout_requests(actor_id, request_key, reservation_id, price_id, operation_id)
        VALUES (?, ?, ?, ?, ?) ON CONFLICT (actor_id, request_key) DO NOTHING
        """,
        customer,
        key,
        reservationId,
        priceId,
        operation);
    return request(customer, key, reservationId, priceId);
  }

  @PreAuthorize("hasRole('CUSTOMER') and #actor == authentication.name")
  @Transactional(timeout = 10)
  public PaymentStatusResponse read(UUID operationId, String actor) {
    var customer = customer(actor);
    var matches =
        jdbc.query(
            """
        SELECT a.id, a.status, a.checkout_url, o.id AS order_id, o.reservation_id, o.currency, o.amount_minor, o.disposition,
          (a.last_error IS NOT NULL OR EXISTS (SELECT 1 FROM payment_inbox i WHERE i.operation_id = a.id
             AND (i.status = 'MANUAL' OR i.conflicting_payload OR EXISTS
               (SELECT 1 FROM durable_work iw WHERE iw.operation_id = i.id AND iw.kind = 'INBOX' AND iw.status = 'MANUAL'))) OR EXISTS
             (SELECT 1 FROM durable_work w WHERE w.operation_id = a.id AND w.status = 'MANUAL')
             OR EXISTS (SELECT 1 FROM payment_refunds f WHERE f.operation_id = a.id AND
               (f.status = 'MANUAL' OR EXISTS(SELECT 1 FROM durable_work fw WHERE fw.operation_id = f.id AND fw.status = 'MANUAL')))) AS requires_review,
          r.status AS reservation_status, r.expires_at > clock_timestamp() AND s.starts_at > clock_timestamp() AS hold_live
        FROM payment_attempts a JOIN payment_orders o ON o.id = a.order_id JOIN reservations r ON r.id = o.reservation_id
        JOIN appointment_slots s ON s.id = r.slot_id
        WHERE a.id = ? AND o.customer_id = ?
        """,
            (row, index) ->
                new PaymentStatusResponse(
                    operationId,
                    row.getObject("order_id", UUID.class),
                    row.getObject("reservation_id", UUID.class),
                    CurrencyCode.valueOf(row.getString("currency")),
                    row.getLong("amount_minor"),
                    row.getString("status"),
                    "PENDING".equals(row.getString("status"))
                            && row.getBoolean("hold_live")
                            && "HELD".equals(row.getString("reservation_status"))
                        ? row.getString("checkout_url")
                        : null,
                    row.getString("disposition"),
                    row.getBoolean("requires_review")),
            operationId,
            customer);
    if (matches.isEmpty()) throw missing();
    return matches.getFirst();
  }

  private UUID customer(String actor) {
    var users =
        jdbc.query(
            "SELECT id FROM users WHERE username = ? AND enabled AND role = 'CUSTOMER' FOR SHARE",
            (row, index) -> row.getObject("id", UUID.class),
            actor);
    if (users.isEmpty()) throw new AccessDeniedException("An enabled customer is required");
    return users.getFirst();
  }

  private CheckoutAccepted request(UUID customer, String key, UUID reservation, UUID price) {
    var matches =
        jdbc.query(
            "SELECT reservation_id, price_id, operation_id FROM payment_checkout_requests WHERE actor_id = ? AND request_key = ?",
            (row, index) -> {
              if (!reservation.equals(row.getObject("reservation_id", UUID.class))
                  || !price.equals(row.getObject("price_id", UUID.class)))
                throw conflict("Idempotency-Key already has different checkout terms");
              return CheckoutAccepted.forOperation(row.getObject("operation_id", UUID.class));
            },
            customer,
            key);
    return matches.isEmpty() ? null : matches.getFirst();
  }

  private ResponseStatusException missing() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment or reservation not found");
  }

  private ResponseStatusException conflict(String detail) {
    return new ResponseStatusException(HttpStatus.CONFLICT, detail);
  }

  private record Hold(
      String status,
      Instant expiresAt,
      Instant startsAt,
      UUID providerId,
      boolean providerActive) {}

  private record Existing(UUID priceId, UUID operationId) {}
}
