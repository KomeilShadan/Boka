package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class ChartIT extends ApiIntegrationTest {
  @Test
  void keepsSeparateChartEntriesForBothCurrencies() {
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_accounts WHERE entity = 'BOKA_SANDBOX'", Integer.class))
        .isEqualTo(12);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM gl_accounts WHERE code = 'PROVIDER_PAYABLE' AND type = 'LIABILITY'",
                Integer.class))
        .isEqualTo(2);
    assertThatThrownBy(
            () ->
                jdbc.update(
                    """
        INSERT INTO gl_accounts(id, entity, currency, code, name, type, normal_side)
        VALUES (gen_random_uuid(), 'BOKA_SANDBOX', 'GBP', 'TEST', 'Invalid', 'ASSET', 'DEBIT')
        """))
        .isInstanceOf(DataIntegrityViolationException.class);
  }
}
