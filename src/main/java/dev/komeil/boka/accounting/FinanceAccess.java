package dev.komeil.boka.accounting;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

@Component
class FinanceAccess {
  private final JdbcTemplate jdbc;

  FinanceAccess(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  UUID require(String username, String role) {
    var actors =
        jdbc.query(
            "SELECT id FROM users WHERE username = ? AND role = ? AND enabled FOR SHARE",
            (row, index) -> row.getObject("id", UUID.class),
            username,
            role);
    if (actors.isEmpty()) throw new AccessDeniedException("An enabled finance account is required");
    return actors.getFirst();
  }
}
