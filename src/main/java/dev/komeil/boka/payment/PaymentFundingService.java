package dev.komeil.boka.payment;

import static dev.komeil.boka.accounting.LedgerService.Side.*;

import dev.komeil.boka.accounting.LedgerService;
import dev.komeil.boka.accounting.LedgerService.*;
import dev.komeil.boka.reservation.ReservationRepository;
import dev.komeil.boka.work.DurableWorkService;
import dev.komeil.boka.work.DurableWorkService.WorkClaim;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class PaymentFundingService {
  private final JdbcTemplate jdbc;
  private final PaymentOperationStore operations;
  private final ReservationRepository reservations;
  private final LedgerService ledger;
  private final DurableWorkService work;

  PaymentFundingService(
      JdbcTemplate jdbc,
      PaymentOperationStore operations,
      ReservationRepository reservations,
      LedgerService ledger,
      DurableWorkService work) {
    this.jdbc = jdbc;
    this.operations = operations;
    this.reservations = reservations;
    this.ledger = ledger;
    this.work = work;
  }

  @Transactional(timeout = 10)
  public void apply(
      WorkClaim claim, PaymentInboxService.Source source, StripeGateway.VerifiedSession verified) {
    var operation = operations.lock(source.operationId());
    var state =
        jdbc.queryForObject(
            "SELECT status FROM payment_inbox WHERE id = ? FOR UPDATE",
            String.class,
            source.inboxId());
    if (!work.lockCurrent(claim)) throw new IllegalStateException("Work lease expired");
    if (!state.equals("RECEIVED")) {
      if (!(state.equals("MANUAL") ? work.manual(claim) : work.complete(claim)))
        throw new IllegalStateException("Work lease expired");
      return;
    }
    if (operation.sessionId() != null && !operation.sessionId().equals(verified.sessionId()))
      throw new ProviderFailure("SESSION_ID_MISMATCH", false);
    var now = operations.now();
    if (!operation.status().equals("SUCCEEDED")) {
      if (verified.paid()) {
        boolean book = operation.hasValidHold(now);
        var destination = book ? "PROVIDER_PAYABLE" : "REFUND_PAYABLE";
        var journal =
            ledger.post(
                new Posting(
                    operation.id(),
                    "payment.received",
                    operation.currency(),
                    operation.effectiveOn(),
                    List.of(
                        new Line("PROVIDER_CLEARING", DEBIT, operation.amountMinor()),
                        new Line(destination, CREDIT, operation.amountMinor())),
                    null));
        var reservation = reservations.findById(operation.reservationId()).orElseThrow();
        if (book) reservation.confirm(now, operation.startsAt());
        else reservation.expireIfDue(now);
        jdbc.update(
            "UPDATE payment_attempts SET status = 'SUCCEEDED', provider_session_id = ?, provider_intent_id = ?, verified_at = clock_timestamp(), last_error = NULL WHERE id = ?",
            verified.sessionId(),
            verified.intentId(),
            operation.id());
        jdbc.update(
            "UPDATE payment_orders SET funding_journal_id = ?, funding_destination = ?, disposition = ? WHERE id = ?",
            journal,
            destination,
            book ? "BOOKED" : "REFUND_DUE",
            operation.orderId());
        reservations.flush();
      } else if (!operation.status().equals("CANCELLED")) {
        jdbc.update(
            "UPDATE payment_attempts SET provider_session_id = ?, checkout_url = ?, status = ?, last_error = NULL WHERE id = ?",
            verified.sessionId(),
            verified.url(),
            verified.expired() ? "CANCELLED" : "PENDING",
            operation.id());
      }
    }
    jdbc.update("UPDATE payment_inbox SET status = 'APPLIED' WHERE id = ?", source.inboxId());
    if (!work.complete(claim)) throw new IllegalStateException("Work lease expired");
  }
}
