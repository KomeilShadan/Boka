package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.identity.RequestLimitService;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class SecurityPersistenceIT extends ApiIntegrationTest {
  @Autowired RequestLimitService limits;
  @Autowired PlatformTransactionManager transactions;

  @BeforeEach
  void resetLimits() {
    jdbc.update("DELETE FROM request_limits");
  }

  @Test
  void concurrentLimitIsSharedAndResetUsesDatabaseTime() throws Exception {
    var ready = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var first =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return limits.allow("test", "actor", 1);
              });
      var second =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return limits.allow("test", "actor", 1);
              });
      assertThat(
              java.util.List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(true, false);
    }
    jdbc.update("UPDATE request_limits SET window_start = clock_timestamp() - interval '1 minute'");
    assertThat(limits.allow("test", "actor", 1)).isTrue();
    assertThat(limits.allow("test", "another", 1)).isTrue();
    jdbc.update("UPDATE request_limits SET window_start = clock_timestamp() - interval '2 days'");
    limits.cleanOldLimits();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM request_limits", Integer.class)).isZero();
  }

  @Test
  void auditIsAtomicAndCannotBeRewritten() {
    var id = jdbc.queryForObject("SELECT id FROM users WHERE username = 'customer1'", UUID.class);
    var before =
        jdbc.queryForObject(
            "SELECT count(*) FROM security_audit WHERE resource_id = ?", Integer.class, id);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              jdbc.update("UPDATE users SET enabled = false WHERE id = ?", id);
              assertThat(
                      jdbc.queryForObject(
                          "SELECT count(*) FROM security_audit WHERE resource_id = ?",
                          Integer.class,
                          id))
                  .isGreaterThan(0);
              status.setRollbackOnly();
            });
    assertThat(jdbc.queryForObject("SELECT enabled FROM users WHERE id = ?", Boolean.class, id))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM security_audit WHERE resource_id = ?", Integer.class, id))
        .isEqualTo(before);
    assertThatThrownBy(() -> jdbc.update("DELETE FROM security_audit"))
        .isInstanceOf(DataIntegrityViolationException.class);
  }
}
