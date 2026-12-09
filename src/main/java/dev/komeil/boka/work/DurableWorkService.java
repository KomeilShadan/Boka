package dev.komeil.boka.work;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DurableWorkService {
  private final JdbcTemplate jdbc;

  public DurableWorkService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void enqueue(UUID operationId, String kind) {
    jdbc.update(
        """
        INSERT INTO durable_work (id, operation_id, kind) VALUES (?, ?, ?)
        ON CONFLICT (operation_id, kind) DO NOTHING
        """,
        UUID.randomUUID(),
        operationId,
        kind);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
  public List<WorkClaim> claim() {
    jdbc.update(
        """
        WITH exhausted AS (
          SELECT id FROM durable_work
          WHERE (status IN ('READY', 'RUNNING') AND retry_until <= clock_timestamp())
             OR (status = 'RUNNING' AND lease_until <= clock_timestamp() AND attempts = 10)
          ORDER BY due_at, id LIMIT 20 FOR UPDATE SKIP LOCKED
        )
        UPDATE durable_work w SET status = 'MANUAL', lease_until = NULL
        FROM exhausted e WHERE w.id = e.id
        """);
    return jdbc.query(
        """
        WITH candidates AS (
          SELECT id FROM durable_work
          WHERE attempts < 10 AND retry_until > clock_timestamp() AND
            ((status = 'READY' AND due_at <= clock_timestamp())
              OR (status = 'RUNNING' AND lease_until <= clock_timestamp()))
          ORDER BY due_at, id LIMIT 20 FOR UPDATE SKIP LOCKED
        )
        UPDATE durable_work w SET status = 'RUNNING',
          lease_until = clock_timestamp() + interval '30 seconds',
          attempts = attempts + 1, generation = generation + 1
        FROM candidates c WHERE w.id = c.id
        RETURNING w.id, w.operation_id, w.kind, w.generation, w.attempts
        """,
        (row, index) ->
            new WorkClaim(
                row.getObject("id", UUID.class),
                row.getObject("operation_id", UUID.class),
                row.getString("kind"),
                row.getLong("generation"),
                row.getInt("attempts")));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean complete(WorkClaim claim) {
    return jdbc.update(
            """
        UPDATE durable_work SET status = 'DONE', lease_until = NULL
        WHERE id = ? AND generation = ? AND status = 'RUNNING' AND lease_until > clock_timestamp()
          AND retry_until > clock_timestamp()
        """,
            claim.id(),
            claim.generation())
        == 1;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
  public boolean retry(WorkClaim claim) {
    return jdbc.update(
            """
        UPDATE durable_work SET
          status = CASE WHEN attempts = 10 OR retry_until <= clock_timestamp() THEN 'MANUAL' ELSE 'READY' END,
          lease_until = NULL,
          due_at = clock_timestamp() + make_interval(secs => LEAST(300, power(2, attempts)) + random())
        WHERE id = ? AND generation = ? AND status = 'RUNNING' AND lease_until > clock_timestamp()
        """,
            claim.id(),
            claim.generation())
        == 1;
  }

  public record WorkClaim(UUID id, UUID operationId, String kind, long generation, int attempts) {}
}
