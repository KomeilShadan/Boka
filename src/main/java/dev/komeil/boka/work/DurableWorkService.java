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

  @Transactional(propagation = Propagation.MANDATORY)
  public void enqueueAt(UUID operationId, String kind, java.time.Instant dueAt) {
    jdbc.update("""
        INSERT INTO durable_work(id, operation_id, kind, due_at, retry_until)
        VALUES (?, ?, ?, ?, ? + interval '23 hours')
        ON CONFLICT (operation_id, kind) DO UPDATE SET
          due_at = least(durable_work.due_at, EXCLUDED.due_at), retry_until = least(durable_work.retry_until, EXCLUDED.retry_until)
        WHERE durable_work.status = 'READY'
        """, UUID.randomUUID(), operationId, kind, java.sql.Timestamp.from(dueAt), java.sql.Timestamp.from(dueAt));
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
  public List<WorkClaim> claim() {
    return claimBatch(20);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
  public List<WorkClaim> claim(int limit) {
    if (limit < 1 || limit > 20) throw new IllegalArgumentException("Claim limit must be 1 to 20");
    return claimBatch(limit);
  }

  private List<WorkClaim> claimBatch(int limit) {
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
          ORDER BY due_at, id LIMIT ? FOR UPDATE SKIP LOCKED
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
                row.getInt("attempts")),
        limit);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockCurrent(WorkClaim claim) {
    var rows =
        jdbc.query(
            "SELECT id FROM durable_work WHERE id = ? FOR UPDATE",
            (row, index) -> row.getObject("id", UUID.class),
            claim.id());
    if (rows.isEmpty()) return false;
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
        SELECT generation = ? AND status = 'RUNNING' AND operation_id = ? AND kind = ?
          AND lease_until > clock_timestamp() AND retry_until > clock_timestamp()
        FROM durable_work WHERE id = ?
        """,
            Boolean.class,
            claim.generation(),
            claim.operationId(),
            claim.kind(),
            claim.id()));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean manual(WorkClaim claim) {
    return jdbc.update(
            """
        UPDATE durable_work SET status = 'MANUAL', lease_until = NULL
        WHERE id = ? AND generation = ? AND status = 'RUNNING' AND lease_until > clock_timestamp()
          AND retry_until > clock_timestamp()
        """,
            claim.id(),
            claim.generation())
        == 1;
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
  public boolean retry(WorkClaim claim) { return requeue(claim, 0); }

  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
  public boolean retry(WorkClaim claim, long minimumSeconds) { return requeue(claim, minimumSeconds); }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean defer(WorkClaim claim, long minimumSeconds) { return requeue(claim, minimumSeconds); }

  private boolean requeue(WorkClaim claim, long minimumSeconds) {
    if (minimumSeconds < 0 || minimumSeconds > 86400) throw new IllegalArgumentException("Retry delay must be 0 to 86400 seconds");
    return jdbc.update(
            """
        UPDATE durable_work SET
          status = CASE WHEN attempts = 10 OR retry_until <= clock_timestamp() THEN 'MANUAL' ELSE 'READY' END,
          lease_until = NULL,
          due_at = clock_timestamp() + make_interval(secs => greatest(?, LEAST(300, power(2, attempts)) + random()))
        WHERE id = ? AND generation = ? AND status = 'RUNNING' AND lease_until > clock_timestamp()
        """,
            minimumSeconds, claim.id(),
            claim.generation())
        == 1;
  }

  public record WorkClaim(UUID id, UUID operationId, String kind, long generation, int attempts) {}
}
