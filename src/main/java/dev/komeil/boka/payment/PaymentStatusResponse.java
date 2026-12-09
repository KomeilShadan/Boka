package dev.komeil.boka.payment;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.util.UUID;

public record PaymentStatusResponse(
    UUID operationId,
    UUID orderId,
    UUID reservationId,
    CurrencyCode currency,
    long amountMinor,
    String status,
    String checkoutUrl,
    String disposition,
    boolean requiresReview) {}
