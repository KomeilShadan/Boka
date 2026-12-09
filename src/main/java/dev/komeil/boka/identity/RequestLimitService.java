package dev.komeil.boka.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RequestLimitService {
  private final JdbcTemplate jdbc;

  public RequestLimitService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Scheduled(fixedDelay = 60000, initialDelay = 60000)
  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
  public void cleanOldLimits() {
    jdbc.update(
        """
        WITH old AS (
          SELECT scope, identity_hash FROM request_limits
          WHERE window_start < clock_timestamp() - interval '1 day'
          ORDER BY window_start LIMIT 1000 FOR UPDATE SKIP LOCKED
        )
        DELETE FROM request_limits r USING old o
        WHERE r.scope = o.scope AND r.identity_hash = o.identity_hash
        """);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
  public boolean allow(String scope, String identity, int maximum) {
    String hash;
    try {
      hash =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(identity.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 required", failure);
    }
    return jdbc.update(
            """
        INSERT INTO request_limits(scope, identity_hash, window_start, hits)
        VALUES (?, ?, date_trunc('minute', clock_timestamp()), 1)
        ON CONFLICT (scope, identity_hash) DO UPDATE SET
          window_start = date_trunc('minute', clock_timestamp()),
          hits = CASE WHEN request_limits.window_start < date_trunc('minute', clock_timestamp())
              THEN 1 ELSE request_limits.hits + 1 END
        WHERE request_limits.window_start < date_trunc('minute', clock_timestamp())
            OR request_limits.hits < ?
        """,
            scope,
            hash,
            maximum)
        == 1;
  }
}
