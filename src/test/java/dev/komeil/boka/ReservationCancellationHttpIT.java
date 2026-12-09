package dev.komeil.boka;

import static org.assertj.core.api.Assertions.assertThat;

import dev.komeil.boka.provider.Provider;
import dev.komeil.boka.reservation.ReservationRepository;
import dev.komeil.boka.slot.AppointmentSlot;
import dev.komeil.boka.slot.SlotRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReservationCancellationHttpIT extends ApiIntegrationTest {
  @Autowired ReservationRepository reservations;
  @Autowired SlotRepository slots;

  @Test
  void cancelsAndReplaysAfterRebookingWithoutChangingCreationReplay() throws Exception {
    var held = hold("customer1");
    String id = json(held).get("id").asString();
    var cancelled = cancel(id, "customer1", "same-key");
    assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(200);
    assertThat(json(cancelled).get("status").asString()).isEqualTo("CANCELLED");
    var slotId = json(held).get("slotId").asString();
    var replacement =
        call(
            "POST",
            "/api/v1/reservations",
            "customer2",
            Map.of("slotId", slotId),
            "Idempotency-Key",
            "replacement");
    assertThat(replacement.statusCode()).isEqualTo(201);
    assertThat(cancel(id, "customer1", "same-key").body()).isEqualTo(cancelled.body());
    assertThat(cancel(id, "customer1", "another-key").body()).isEqualTo(cancelled.body());
    var creationReplay =
        call(
            "POST",
            "/api/v1/reservations",
            "customer1",
            Map.of("slotId", slotId),
            "Idempotency-Key",
            "same-key");
    assertThat(creationReplay.body()).isEqualTo(held.body());
    assertThat(
            json(call(
                    "GET",
                    "/api/v1/reservations/" + json(replacement).get("id").asString(),
                    "customer2",
                    null))
                .get("status")
                .asString())
        .isEqualTo("HELD");
  }

  @Test
  void rejectsForeignTargetsAndChangedTargetForTheSameKey() throws Exception {
    var first = json(hold("customer1")).get("id").asString();
    var second = json(hold("customer1", "second-create")).get("id").asString();
    assertThat(cancel(first, "customer2", "same-key").statusCode()).isEqualTo(404);
    assertThat(cancel(UUID.randomUUID().toString(), "customer1", "same-key").statusCode())
        .isEqualTo(404);
    assertThat(cancel(first, "customer1", "same-key").statusCode()).isEqualTo(200);
    assertThat(cancel(second, "customer1", "same-key").statusCode()).isEqualTo(409);
    assertThat(
            json(call("GET", "/api/v1/reservations/" + second, "customer1", null))
                .get("status")
                .asString())
        .isEqualTo("HELD");
  }

  @Test
  void rejectsRolesMalformedIdsAndInvalidKeys() throws Exception {
    String id = json(hold("customer1")).get("id").asString();
    assertThat(cancel(id, null, "cancel").statusCode()).isEqualTo(401);
    assertThat(cancel(id, "admin", "cancel").statusCode()).isEqualTo(403);
    assertThat(call("POST", path(id), "customer1", null).statusCode()).isEqualTo(400);
    for (String key : List.of("", "has space", "x".repeat(129))) {
      assertThat(cancel(id, "customer1", key).statusCode()).isEqualTo(400);
    }
    assertThat(cancel("1-1-1-1-1", "customer1", "cancel").statusCode()).isEqualTo(400);
    assertThat(
            call(
                    "POST",
                    path(id),
                    "customer1",
                    null,
                    "Idempotency-Key",
                    "a",
                    "Idempotency-Key",
                    "b")
                .statusCode())
        .isEqualTo(400);
  }

  @Test
  void overdueFailureRollsBackItsRequestClaim() throws Exception {
    String id = json(hold("customer1")).get("id").asString();
    jdbc.update(
        "UPDATE reservations SET expires_at = created_at + interval '1 microsecond' WHERE id = ?",
        UUID.fromString(id));
    var response = cancel(id, "customer1", "failed-cancel");
    assertThat(response.statusCode()).isEqualTo(409);
    assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM idempotency_records WHERE operation = 'reservation.cancel.v1'",
                Integer.class))
        .isZero();
  }

  @Test
  void responseStorageFailureRollsBackCancellationAndAllowsRetry() throws Exception {
    String id = json(hold("customer1")).get("id").asString();
    jdbc.execute(
        "ALTER TABLE idempotency_records ADD CONSTRAINT test_reject_cancel_response "
            + "CHECK (operation <> 'reservation.cancel.v1' OR response_body IS NULL)");
    try {
      assertThat(cancel(id, "customer1", "storage-failure").statusCode()).isEqualTo(500);
      assertThat(
              json(call("GET", "/api/v1/reservations/" + id, "customer1", null))
                  .get("status")
                  .asString())
          .isEqualTo("HELD");
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM idempotency_records WHERE operation = 'reservation.cancel.v1'",
                  Integer.class))
          .isZero();
    } finally {
      jdbc.execute("ALTER TABLE idempotency_records DROP CONSTRAINT test_reject_cancel_response");
    }
    assertThat(cancel(id, "customer1", "storage-failure").statusCode()).isEqualTo(200);
  }

  @Test
  void concurrentIdenticalRequestsCommitOneCancellationRecord() throws Exception {
    String id = json(hold("customer1")).get("id").asString();
    var ready = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var first =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return cancel(id, "customer1", "race");
              });
      var second =
          threads.submit(
              () -> {
                ready.await(5, TimeUnit.SECONDS);
                return cancel(id, "customer1", "race");
              });
      var left = first.get(25, TimeUnit.SECONDS);
      var right = second.get(25, TimeUnit.SECONDS);
      assertThat(left.statusCode()).isEqualTo(200);
      assertThat(right.statusCode()).isEqualTo(200);
      assertThat(left.body()).isEqualTo(right.body());
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM idempotency_records WHERE operation = 'reservation.cancel.v1'",
                Integer.class))
        .isEqualTo(1);
  }

  private java.net.http.HttpResponse<String> hold(String customer) throws Exception {
    return hold(customer, "same-key");
  }

  private java.net.http.HttpResponse<String> hold(String customer, String key) throws Exception {
    var now = reservations.currentDatabaseTime();
    var provider = providers.saveAndFlush(new Provider("Cancellation HTTP fixture"));
    var slot =
        slots.saveAndFlush(
            new AppointmentSlot(provider, now.plusSeconds(3600), now.plusSeconds(5400), now));
    var response =
        call(
            "POST",
            "/api/v1/reservations",
            customer,
            Map.of("slotId", slot.getId()),
            "Idempotency-Key",
            key);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
    return response;
  }

  private java.net.http.HttpResponse<String> cancel(String id, String customer, String key)
      throws Exception {
    return call("POST", path(id), customer, null, "Idempotency-Key", key);
  }

  private String path(String id) {
    return "/api/v1/reservations/" + id + "/cancel";
  }
}
