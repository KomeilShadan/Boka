package dev.komeil.boka.payment;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

record CheckoutOperation(
    UUID id,
    UUID orderId,
    UUID reservationId,
    UUID slotId,
    String account,
    String providerKey,
    String apiVersion,
    CurrencyCode currency,
    long amountMinor,
    LocalDate effectiveOn,
    String requestBody,
    String sessionId,
    String status,
    String reservationStatus,
    Instant expiresAt,
    Instant startsAt,
    boolean providerActive) {
  boolean hasValidHold(Instant now) {
    return reservationStatus.equals("HELD")
        && now.isBefore(expiresAt)
        && now.isBefore(startsAt)
        && providerActive;
  }
}
