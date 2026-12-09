package dev.komeil.boka;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManagerFactory;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReservationListHttpIT extends ApiIntegrationTest {
  private static final String PATH = "/api/v1/me/reservations";
  @Autowired EntityManagerFactory entityManagerFactory;

  @Test
  void paginatesAllStatesInStableOrderAndScopesContentAndCountToOwner() throws Exception {
    var ids = new ArrayList<String>();
    for (String status : List.of("HELD", "CONFIRMED", "CANCELLED", "EXPIRED")) {
      ids.add(reservation("customer1", status).toString());
    }
    reservation("customer2", "HELD");
    // PostgreSQL UUID ordering follows the fixed-width hex representation.
    ids.sort(java.util.Comparator.reverseOrder());
    var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    statistics.clear();
    var first = call("GET", PATH + "?size=2", "customer1", null);
    assertThat(first.statusCode()).isEqualTo(200);
    // Authentication, account check, page content and count.
    assertThat(statistics.getPrepareStatementCount()).isEqualTo(4);
    assertThat(json(first).get("totalElements").asLong()).isEqualTo(4);
    assertThat(json(first).get("totalPages").asInt()).isEqualTo(2);
    assertThat(json(first).get("items").get(0).get("id").asString()).isEqualTo(ids.get(0));
    assertThat(json(first).get("items").get(1).get("id").asString()).isEqualTo(ids.get(1));
    assertThat(json(first).get("items").get(0).has("customerId")).isFalse();
    var second = call("GET", PATH + "?page=1&size=2", "customer1", null);
    assertThat(second.statusCode()).isEqualTo(200);
    assertThat(json(second).get("items").get(0).get("id").asString()).isEqualTo(ids.get(2));
    assertThat(json(second).get("items").get(1).get("id").asString()).isEqualTo(ids.get(3));
    var foreign = call("GET", PATH, "customer2", null);
    assertThat(json(foreign).get("totalElements").asLong()).isEqualTo(1);
    var empty = call("GET", PATH + "?page=10&size=2", "customer1", null);
    assertThat(json(empty).get("items").size()).isZero();
    assertThat(json(empty).get("totalElements").asLong()).isEqualTo(4);
  }

  @Test
  void sortsNewerCreationBeforeUuidTieBreaker() throws Exception {
    var older = reservation("customer1", "EXPIRED");
    var newer = reservation("customer1", "HELD");
    jdbc.update(
        "UPDATE reservations SET created_at = created_at - interval '1 day' WHERE id = ?", older);
    var response = call("GET", PATH, "customer1", null);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(json(response).get("items").get(0).get("id").asString()).isEqualTo(newer.toString());
    assertThat(json(response).get("items").get(1).get("id").asString()).isEqualTo(older.toString());
  }

  @Test
  void emptyHistoryUsesTheExistingPageShape() throws Exception {
    var response = call("GET", PATH, "customer1", null);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body())
        .contains(
            "\"items\":[]", "\"page\":0", "\"size\":20", "\"totalElements\":0", "\"totalPages\":0");
  }

  @Test
  void enforcesRolesAndPageLimits() throws Exception {
    assertThat(call("GET", PATH, null, null).statusCode()).isEqualTo(401);
    assertThat(call("GET", PATH, "admin", null).statusCode()).isEqualTo(403);
    for (String query : List.of("?page=-1", "?page=10001", "?size=0", "?size=101", "?page=abc")) {
      var response = call("GET", PATH + query, "customer1", null);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
      assertThat(response.headers().firstValue("Content-Type"))
          .hasValue("application/problem+json");
    }
  }

  private UUID reservation(String username, String status) {
    var id = UUID.randomUUID();
    var customer =
        jdbc.queryForObject("SELECT id FROM users WHERE username = ?", UUID.class, username);
    jdbc.update("INSERT INTO providers VALUES (?, 'List fixture', true)", id);
    var created = OffsetDateTime.parse("2026-01-01T00:00:00Z");
    jdbc.update(
        "INSERT INTO appointment_slots VALUES (?, ?, ?, ?, ?)",
        id,
        id,
        created.plusDays(2),
        created.plusDays(2).plusMinutes(30),
        created);
    jdbc.update(
        "INSERT INTO reservations VALUES (?, ?, ?, ?, ?, ?, ?)",
        id,
        id,
        customer,
        status,
        created.plusMinutes(5),
        created,
        created);
    return id;
  }
}
