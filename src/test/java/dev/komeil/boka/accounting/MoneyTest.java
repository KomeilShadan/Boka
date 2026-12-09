package dev.komeil.boka.accounting;

import static dev.komeil.boka.accounting.Money.CurrencyCode.*;
import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class MoneyTest {
  @Test
  void addsExactMinorUnitsAndRejectsCrossCurrencyOrOutOfRangeValues() {
    assertThat(new Money(USD, 10).plus(new Money(USD, 20))).isEqualTo(new Money(USD, 30));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Money(USD, 10).plus(new Money(EUR, 20)));
    assertThatIllegalArgumentException().isThrownBy(() -> new Money(USD, -1));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Money(EUR, Money.MAX_MINOR_UNITS).plus(new Money(EUR, 1)));
  }
}
