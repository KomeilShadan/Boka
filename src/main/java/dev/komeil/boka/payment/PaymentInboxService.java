package dev.komeil.boka.payment;

import dev.komeil.boka.work.DurableWorkService;
import dev.komeil.boka.work.DurableWorkService.WorkClaim;
import java.security.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.*;

@Service
@ConditionalOnProperty(name = "boka.payment.enabled", havingValue = "true")
class PaymentInboxService {
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;
  private final PaymentProperties properties;
  private final DurableWorkService work;
  private final PaymentOperationStore operations;

  PaymentInboxService(
      JdbcTemplate jdbc,
      ObjectMapper mapper,
      PaymentProperties properties,
      DurableWorkService work,
      PaymentOperationStore operations) {
    this.jdbc = jdbc;
    this.mapper = mapper;
    this.properties = properties;
    this.work = work;
    this.operations = operations;
  }

  @Transactional(timeout = 10)
  public void accept(byte[] payload) {
    JsonNode event;
    try {
      event = mapper.readTree(payload);
    } catch (RuntimeException failure) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event JSON");
    }
    var eventId = text(event, "id");
    var type = text(event, "type");
    if (eventId == null
        || !eventId.matches("evt_[A-Za-z0-9_]{1,190}")
        || type == null
        || type.length() > 100)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event identity");
    boolean supported =
        Set.of(
                "checkout.session.completed",
                "checkout.session.expired",
                "checkout.session.async_payment_succeeded")
            .contains(type);
    var data = event.path("data").path("object");
    var session = text(data, "id");
    UUID operation = null;
    try {
      operation = UUID.fromString(text(data.path("metadata"), "operation_id"));
    } catch (IllegalArgumentException | NullPointerException ignored) {
    }
    var matches =
        operation == null
            ? List.<String>of()
            : jdbc.query(
                "SELECT api_version FROM payment_attempts WHERE id = ?",
                (row, index) -> row.getString("api_version"),
                operation);
    if (matches.isEmpty()) operation = null;
    boolean valid =
        operation != null
            && session != null
            && session.matches("cs_test_[A-Za-z0-9_]{1,190}")
            && event.has("livemode")
            && event.get("livemode").isBoolean()
            && !event.get("livemode").asBoolean()
            && (text(event, "account") == null
                || properties.accountId().equals(text(event, "account")))
            && matches.getFirst().equals(text(event, "api_version"));
    var status = !supported ? "IGNORED" : valid ? "RECEIVED" : "MANUAL";
    var id = UUID.randomUUID();
    var hash = hash(payload);
    int inserted =
        jdbc.update(
            """
        INSERT INTO payment_inbox(id, provider_account, event_id, event_type, operation_id, session_id, payload, payload_hash, status, error_code)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (provider_account, event_id) DO NOTHING
        """,
            id,
            properties.accountId(),
            eventId,
            type,
            operation,
            session != null && session.length() <= 200 ? session : null,
            payload,
            hash,
            status,
            status.equals("MANUAL") ? "EVENT_BINDING_MISMATCH" : null);
    if (inserted == 0) {
      jdbc.update(
          """
          UPDATE payment_inbox SET conflicting_payload = true, error_code = 'EVENT_PAYLOAD_CHANGED',
            status = CASE WHEN status = 'APPLIED' THEN status ELSE 'MANUAL' END
          WHERE provider_account = ? AND event_id = ? AND payload_hash <> ?
          """,
          properties.accountId(),
          eventId,
          hash);
    } else if (status.equals("RECEIVED")) work.enqueue(id, "INBOX");
  }

  Source source(UUID id) {
    return jdbc.queryForObject(
        "SELECT operation_id, session_id FROM payment_inbox WHERE id = ?",
        (row, index) ->
            new Source(id, row.getObject("operation_id", UUID.class), row.getString("session_id")),
        id);
  }

  @Transactional(timeout = 10)
  public boolean finishIfTerminal(WorkClaim claim) {
    var state =
        jdbc.queryForObject(
            "SELECT status FROM payment_inbox WHERE id = ? FOR UPDATE",
            String.class,
            claim.operationId());
    if (state.equals("RECEIVED")) return false;
    if (!work.lockCurrent(claim)) return true;
    boolean completed = state.equals("MANUAL") ? work.manual(claim) : work.complete(claim);
    if (!completed) throw new IllegalStateException("Work lease expired");
    return true;
  }

  @Transactional(timeout = 10)
  public void manual(WorkClaim claim, String code) {
    var source = source(claim.operationId());
    var operation = operations.lock(source.operationId());
    jdbc.queryForObject(
        "SELECT id FROM payment_inbox WHERE id = ? FOR UPDATE", UUID.class, source.inboxId());
    if (!work.lockCurrent(claim)) return;
    jdbc.update(
        "UPDATE payment_inbox SET status = 'MANUAL', error_code = ? WHERE id = ?",
        code,
        source.inboxId());
    jdbc.update(
        "UPDATE payment_attempts SET status = CASE WHEN status = 'SUCCEEDED' THEN status ELSE 'MANUAL' END, last_error = ? WHERE id = ?",
        code,
        operation.id());
    if (!work.manual(claim)) throw new IllegalStateException("Work lease expired");
  }

  private String text(JsonNode node, String field) {
    var value = node == null ? null : node.get(field);
    return value != null && value.isString() ? value.asString() : null;
  }

  private String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  record Source(UUID inboxId, UUID operationId, String sessionId) {}
}
