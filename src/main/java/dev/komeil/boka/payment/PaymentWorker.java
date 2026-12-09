package dev.komeil.boka.payment;

import dev.komeil.boka.work.DurableWorkService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "boka.payment.enabled", havingValue = "true")
public class PaymentWorker {
  private static final Logger log = LoggerFactory.getLogger(PaymentWorker.class);
  private final PaymentProperties properties;
  private final DurableWorkService work;
  private final CheckoutPreparationService checkout;
  private final StripeGateway gateway;
  private final PaymentInboxService inbox;
  private final PaymentFundingService funding;
  private final PaymentOperationStore operations;

  public PaymentWorker(
      PaymentProperties properties,
      DurableWorkService work,
      CheckoutPreparationService checkout,
      StripeGateway gateway,
      PaymentInboxService inbox,
      PaymentFundingService funding,
      PaymentOperationStore operations) {
    this.properties = properties;
    this.work = work;
    this.checkout = checkout;
    this.gateway = gateway;
    this.inbox = inbox;
    this.funding = funding;
    this.operations = operations;
  }

  @Scheduled(fixedDelayString = "${boka.payment.worker-delay:PT1S}")
  void poll() {
    if (properties.workerEnabled()) runOnce();
  }

  public boolean runOnce() {
    var claims = work.claim(1);
    if (claims.isEmpty()) return false;
    var claim = claims.getFirst();
    try {
      if (claim.kind().equals("CHECKOUT")) {
        var operation = checkout.prepare(claim);
        if (operation != null) checkout.store(claim, gateway.create(operation));
      } else if (claim.kind().equals("INBOX")) {
        if (!inbox.finishIfTerminal(claim)) {
          var source = inbox.source(claim.operationId());
          var operation = operations.load(source.operationId());
          funding.apply(claim, source, gateway.retrieve(operation, source.sessionId()));
        }
      } else throw new IllegalStateException("Unsupported payment work kind");
    } catch (ProviderFailure failure) {
      if (failure.retryable()) work.retry(claim);
      else if (claim.kind().equals("INBOX")) inbox.manual(claim, failure.getMessage());
      else checkout.manual(claim, failure.getMessage());
      log.warn("Payment work {} encountered {}", claim.id(), failure.getMessage());
    } catch (RuntimeException failure) {
      work.retry(claim);
      log.warn("Payment work {} encountered {}", claim.id(), failure.getClass().getSimpleName());
    }
    return true;
  }
}
