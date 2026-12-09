package dev.komeil.boka;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

abstract class FinanceIntegrationTest extends ApiIntegrationTest {
  String preparer;
  String approver;

  @BeforeEach
  void financeActors() {
    preparer = actor("FINANCE_PREPARER");
    approver = actor("FINANCE_APPROVER");
  }

  LocalDate today() {
    return jdbc.queryForObject(
        "SELECT (clock_timestamp() AT TIME ZONE 'UTC')::date", LocalDate.class);
  }

  String actor(String role) {
    var name = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO users VALUES (?, ?, 'unused', ?, true, clock_timestamp())",
        UUID.randomUUID(),
        name,
        role);
    return name;
  }

  static <T> T as(String name, String role, Supplier<T> action) {
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(
        UsernamePasswordAuthenticationToken.authenticated(
            name, "unused", List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    SecurityContextHolder.setContext(context);
    try {
      return action.get();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }
}
