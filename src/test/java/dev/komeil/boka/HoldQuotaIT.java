package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import dev.komeil.boka.reservation.IdempotencyRepository;
import dev.komeil.boka.reservation.ReservationHoldService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class HoldQuotaIT extends ApiIntegrationTest {
  @Autowired ReservationHoldService holds;
  @Autowired IdempotencyRepository requests;
  @Autowired PlatformTransactionManager transactions;

  @Test
  void concurrentForeignKeyClaimsCanAcquireQuotaLockAndOnlyOneTenthHold() throws Exception {
    var customer =
        jdbc.queryForObject("SELECT id FROM users WHERE username = 'customer1'", UUID.class);
    for (int i = 0; i < 9; i++) {
      var slot = slot();
      jdbc.update(
          """
          INSERT INTO reservations VALUES (?, ?, ?, 'HELD', clock_timestamp() + interval '5 minutes',
            clock_timestamp(), clock_timestamp())
          """,
          UUID.randomUUID(),
          slot,
          customer);
    }
    var firstSlot = slot();
    var secondSlot = slot();
    var bothClaims = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var first = threads.submit(() -> compete(customer, firstSlot, bothClaims));
      var second = threads.submit(() -> compete(customer, secondSlot, bothClaims));
      assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(201, 429);
    }
    assertThat(jdbc.queryForObject("SELECT count(*) FROM reservations", Integer.class))
        .isEqualTo(10);
  }

  private int compete(UUID customer, UUID slot, CyclicBarrier barrier) {
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken(
            "customer1", null, List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER"))));
    SecurityContextHolder.setContext(context);
    try {
      return new TransactionTemplate(transactions)
          .execute(
              status -> {
                requests.claim(
                    UUID.randomUUID(),
                    customer,
                    "reservation.create.v1",
                    UUID.randomUUID().toString(),
                    "a".repeat(64));
                try {
                  barrier.await(5, TimeUnit.SECONDS);
                } catch (Exception failure) {
                  throw new IllegalStateException(failure);
                }
                holds.acquireHold(slot, "customer1");
                return 201;
              });
    } catch (ResponseStatusException rejected) {
      return rejected.getStatusCode().value();
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  private UUID slot() {
    var id = UUID.randomUUID();
    jdbc.update("INSERT INTO providers VALUES (?, 'Quota fixture', true)", id);
    jdbc.update(
        """
        INSERT INTO appointment_slots VALUES (?, ?, clock_timestamp() + interval '1 hour',
          clock_timestamp() + interval '2 hours', clock_timestamp())
        """,
        id,
        id);
    return id;
  }
}
