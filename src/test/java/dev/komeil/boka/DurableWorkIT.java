package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.work.DurableWorkService;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class DurableWorkIT extends ApiIntegrationTest {
  @Autowired DurableWorkService work;
  @Autowired PlatformTransactionManager transactions;

  @BeforeEach
  void cleanWork() {
    jdbc.update("DELETE FROM durable_work");
  }

  @Test
  void enqueueSharesBusinessRollbackAndSuccessfulEnqueueDeduplicates() {
    var operation = UUID.randomUUID();
    var tx = new TransactionTemplate(transactions);
    tx.executeWithoutResult(
        status -> {
          work.enqueue(operation, "CHECKOUT");
          status.setRollbackOnly();
        });
    assertThat(work.claim()).isEmpty();
    tx.executeWithoutResult(
        status -> {
          work.enqueue(operation, "CHECKOUT");
          work.enqueue(operation, "CHECKOUT");
        });
    assertThat(work.claim()).hasSize(1);
    assertThat(work.claim()).isEmpty();
  }

  @Test
  void expiredLeaseIsReclaimedAndStaleResultsCannotFinishOrRetryIt() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(status -> work.enqueue(UUID.randomUUID(), "REFUND"));
    var first = work.claim().getFirst();
    jdbc.update("UPDATE durable_work SET lease_until = clock_timestamp() - interval '1 second'");
    var next = work.claim().getFirst();
    assertThat(next.generation()).isEqualTo(first.generation() + 1);
    assertThat(work.retry(first)).isFalse();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              assertThat(work.complete(first)).isFalse();
              assertThat(work.complete(next)).isTrue();
            });
    assertThat(work.claim()).isEmpty();
  }

  @Test
  void concurrentClaimsAreDisjointAndBounded() throws Exception {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              for (int i = 0; i < 21; i++) work.enqueue(UUID.randomUUID(), "CHECKOUT");
            });
    var ready = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var first =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return work.claim();
              });
      var second =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return work.claim();
              });
      var left = first.get(10, TimeUnit.SECONDS);
      var right = second.get(10, TimeUnit.SECONDS);
      assertThat(left.size() + right.size()).isEqualTo(21);
      assertThat(left.size()).isLessThanOrEqualTo(20);
      assertThat(right.size()).isLessThanOrEqualTo(20);
      assertThat(
              java.util.stream.Stream.concat(left.stream(), right.stream())
                  .map(c -> c.id())
                  .distinct()
                  .count())
          .isEqualTo(21);
    }
  }

  @Test
  void agedQueuedAndAbandonedWorkRequiresManualResolution() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              work.enqueue(UUID.randomUUID(), "CHECKOUT");
              work.enqueue(UUID.randomUUID(), "REFUND");
            });
    var claims = work.claim();
    jdbc.update(
        "UPDATE durable_work SET status = 'READY', lease_until = NULL WHERE id = ?",
        claims.getFirst().id());
    jdbc.update("UPDATE durable_work SET retry_until = clock_timestamp() - interval '1 second'");
    assertThat(work.claim()).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM durable_work WHERE status = 'MANUAL'", Integer.class))
        .isEqualTo(2);
  }

  @Test
  void retryIsDelayedAndExhaustionSurvivesWorkerRestart() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(status -> work.enqueue(UUID.randomUUID(), "CHECKOUT"));
    var first = work.claim().getFirst();
    assertThat(work.retry(first)).isTrue();
    assertThat(work.claim()).isEmpty();
    jdbc.update(
        "UPDATE durable_work SET due_at = clock_timestamp() - interval '1 second', attempts = 9");
    var last = work.claim().getFirst();
    assertThat(last.attempts()).isEqualTo(10);
    jdbc.update("UPDATE durable_work SET lease_until = clock_timestamp() - interval '1 second'");
    assertThat(work.claim()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT status FROM durable_work", String.class))
        .isEqualTo("MANUAL");
  }
}
