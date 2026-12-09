package dev.komeil.boka.payment;

import dev.komeil.boka.accounting.Money.CurrencyCode;
import java.util.UUID;

public record PriceResponse(
    UUID id,
    UUID slotId,
    int version,
    CurrencyCode currency,
    long amountMinor,
    String ruleVersion,
    long taxMinor,
    long commissionMinor) {}
