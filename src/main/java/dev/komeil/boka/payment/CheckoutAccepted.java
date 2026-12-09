package dev.komeil.boka.payment;

import java.util.UUID;

public record CheckoutAccepted(UUID operationId, String statusUrl) {
  static CheckoutAccepted forOperation(UUID id) {
    return new CheckoutAccepted(id, "/api/v1/payments/operations/" + id);
  }
}
