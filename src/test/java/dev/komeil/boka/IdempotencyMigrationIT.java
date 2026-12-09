package dev.komeil.boka;

import static org.assertj.core.api.Assertions.*;

import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
class IdempotencyMigrationIT {
  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.6-bookworm");

  @Test
  void upgradesAnExistingV4BookingThroughAccountingWithoutRewritingHistory() throws Exception {
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .target("4")
        .load()
        .migrate();
    var id = UUID.randomUUID();
    try (var connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      statement.executeUpdate(
          "INSERT INTO providers VALUES ('" + id + "', 'Existing provider', true)");
      statement.executeUpdate(
          "INSERT INTO users VALUES ('"
              + id
              + "', 'existing', 'not-a-real-password-hash', 'CUSTOMER', true, now())");
      statement.executeUpdate(
          "INSERT INTO appointment_slots VALUES ('"
              + id
              + "', '"
              + id
              + "', '2030-01-01T12:00:00Z', '2030-01-01T12:30:00Z', now())");
      statement.executeUpdate(
          "INSERT INTO reservations VALUES ('"
              + id
              + "', '"
              + id
              + "', '"
              + id
              + "', 'CONFIRMED', '2026-01-01T00:05:00Z', '2026-01-01T00:00:00Z', '2026-01-01T00:01:00Z')");
    }
    var flyway =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .target("5")
            .load();
    assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
    assertThat(flyway.migrate().migrationsExecuted).isZero();
    try (var connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement =
            connection.prepareStatement(
                """
            INSERT INTO idempotency_records
              (id, actor_id, operation, request_key, request_hash, reservation_id, response_status, response_body)
            VALUES (?, ?, 'reservation.create.v1', 'preserved', ?, ?, 201, '{"status":"HELD"}')
            """)) {
      statement.setObject(1, UUID.randomUUID());
      statement.setObject(2, id);
      statement.setString(3, "a".repeat(64));
      statement.setObject(4, id);
      statement.executeUpdate();
    }
    var expiryUpgrade =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .target("6")
            .load();
    assertThat(expiryUpgrade.migrate().migrationsExecuted).isEqualTo(1);
    assertThat(expiryUpgrade.migrate().migrationsExecuted).isZero();
    var historyUpgrade =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .target("7")
            .load();
    assertThat(historyUpgrade.migrate().migrationsExecuted).isEqualTo(1);
    assertThat(historyUpgrade.migrate().migrationsExecuted).isZero();
    var cancellationUpgrade =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .target("8")
            .load();
    assertThat(cancellationUpgrade.migrate().migrationsExecuted).isEqualTo(1);
    assertThat(cancellationUpgrade.migrate().migrationsExecuted).isZero();
    var securityUpgrade =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .target("11")
            .load();
    assertThat(securityUpgrade.migrate().migrationsExecuted).isEqualTo(3);
    assertThat(securityUpgrade.migrate().migrationsExecuted).isZero();
    var accountingUpgrade =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .target("15")
            .load();
    assertThat(accountingUpgrade.migrate().migrationsExecuted).isEqualTo(4);
    assertThat(accountingUpgrade.migrate().migrationsExecuted).isZero();
    try (var connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      try (var result = statement.executeQuery("SELECT id, status FROM reservations")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getObject(1, UUID.class)).isEqualTo(id);
        assertThat(result.getString(2)).isEqualTo("CONFIRMED");
        assertThat(result.next()).isFalse();
      }
      try (var result = statement.executeQuery("SELECT count(*) FROM idempotency_records")) {
        result.next();
        assertThat(result.getInt(1)).isEqualTo(1);
      }
      try (var result =
          statement.executeQuery("SELECT to_regclass('reservations_held_expiry_idx')")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(1)).isEqualTo("reservations_held_expiry_idx");
      }
    }
  }
}
