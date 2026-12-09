package dev.komeil.boka.accounting;

import java.util.Objects;

public record Money(CurrencyCode currency, long minorUnits) {
  public static final long MAX_MINOR_UNITS = 999_999_999_999_999L;

  public Money {
    Objects.requireNonNull(currency);
    if (minorUnits < 0 || minorUnits > MAX_MINOR_UNITS) {
      throw new IllegalArgumentException("Amount is outside the supported minor-unit range");
    }
  }

  public Money plus(Money other) {
    if (currency != other.currency) throw new IllegalArgumentException("Currencies must match");
    return new Money(currency, Math.addExact(minorUnits, other.minorUnits));
  }

  public enum CurrencyCode {
    USD,
    EUR
  }
}
