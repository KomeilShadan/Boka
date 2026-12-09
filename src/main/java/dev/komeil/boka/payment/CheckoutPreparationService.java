package dev.komeil.boka.payment;

import dev.komeil.boka.work.DurableWorkService;
import dev.komeil.boka.work.DurableWorkService.WorkClaim;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class CheckoutPreparationService {
  private final JdbcTemplate jdbc;
  private final PaymentOperationStore operations;
  private final DurableWorkService work;
  private final PaymentProperties properties;

  CheckoutPreparationService(
      JdbcTemplate jdbc,
      PaymentOperationStore operations,
      DurableWorkService work,
      PaymentProperties properties) {
    this.jdbc = jdbc;
    this.operations = operations;
    this.work = work;
    this.properties = properties;
  }

  @Transactional(timeout = 10)
  public CheckoutOperation prepare(WorkClaim claim) {
    var operation = operations.lock(claim.operationId());
    if (!work.lockCurrent(claim)) return null;
    if (!operation.status().equals("CREATED") && !operation.status().equals("UNKNOWN")) {
      if (!work.complete(claim)) throw new IllegalStateException("Work lease expired");
      return null;
    }
    var now = operations.now();
    if (operation.status().equals("CREATED") && !operation.hasValidHold(now)) {
      jdbc.update("UPDATE payment_attempts SET status = 'CANCELLED' WHERE id = ?", operation.id());
      if (!work.complete(claim)) throw new IllegalStateException("Work lease expired");
      return null;
    }
    if (operation.requestBody() == null) {
      var parameters = new LinkedHashMap<String, String>();
      parameters.put("mode", "payment");
      parameters.put("payment_method_types[0]", "card");
      parameters.put("line_items[0][quantity]", "1");
      parameters.put(
          "line_items[0][price_data][currency]",
          operation.currency().name().toLowerCase(Locale.ROOT));
      parameters.put(
          "line_items[0][price_data][unit_amount]", Long.toString(operation.amountMinor()));
      parameters.put("line_items[0][price_data][product_data][name]", "Appointment reservation");
      parameters.put("client_reference_id", operation.id().toString());
      parameters.put("metadata[operation_id]", operation.id().toString());
      parameters.put("metadata[order_id]", operation.orderId().toString());
      parameters.put("payment_intent_data[metadata][operation_id]", operation.id().toString());
      parameters.put("payment_intent_data[metadata][order_id]", operation.orderId().toString());
      parameters.put("success_url", properties.returnUrl().toString());
      parameters.put("cancel_url", properties.returnUrl().toString());
      parameters.put("expires_at", Long.toString(now.plusSeconds(3600).getEpochSecond()));
      var body =
          parameters.entrySet().stream()
              .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
              .collect(java.util.stream.Collectors.joining("&"));
      jdbc.update(
          "UPDATE payment_attempts SET provider_request = ?, first_sent_at = clock_timestamp(), status = 'UNKNOWN' WHERE id = ?",
          body,
          operation.id());
    }
    return operations.load(operation.id());
  }

  @Transactional(timeout = 10)
  public void store(WorkClaim claim, StripeGateway.Session session) {
    var operation = operations.lock(claim.operationId());
    if (!work.lockCurrent(claim)) throw new IllegalStateException("Work lease expired");
    if (!operation.status().equals("CREATED")
        && !operation.status().equals("UNKNOWN")
        && !operation.status().equals("PENDING")) {
      if (!work.complete(claim)) throw new IllegalStateException("Work lease expired");
      return;
    }
    jdbc.update(
        "UPDATE payment_attempts SET provider_session_id = ?, checkout_url = ?, status = 'PENDING', last_error = NULL WHERE id = ?",
        session.id(),
        session.url(),
        operation.id());
    if (!work.complete(claim)) throw new IllegalStateException("Work lease expired");
  }

  @Transactional(timeout = 10)
  public void manual(WorkClaim claim, String code) {
    var operation = operations.lock(claim.operationId());
    if (!work.lockCurrent(claim)) return;
    jdbc.update(
        "UPDATE payment_attempts SET status = CASE WHEN status = 'SUCCEEDED' THEN status ELSE 'MANUAL' END, last_error = ? WHERE id = ?",
        code,
        operation.id());
    if (!work.manual(claim)) throw new IllegalStateException("Work lease expired");
  }

  private String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}
