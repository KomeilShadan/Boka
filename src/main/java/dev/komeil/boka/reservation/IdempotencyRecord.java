package dev.komeil.boka.reservation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "idempotency_records")
public class IdempotencyRecord {
  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private UUID actorId;

  @Column(nullable = false, updatable = false, length = 40)
  private String operation;

  @Column(nullable = false, updatable = false, length = 128)
  private String requestKey;

  @Column(nullable = false, updatable = false, length = 64)
  private String requestHash;

  private UUID reservationId;
  private Integer responseStatus;

  @Column(columnDefinition = "text")
  private String responseBody;

  @Column(nullable = false, updatable = false)
  private Instant createdAt;

  protected IdempotencyRecord() {}

  boolean matches(String hash) {
    return requestHash.equals(hash);
  }

  void complete(UUID reservationId, String body) {
    complete(reservationId, 201, body);
  }

  void complete(UUID reservationId, int statusCode, String body) {
    if (responseBody != null)
      throw new IllegalStateException("Mutation result is already recorded");
    this.reservationId = reservationId;
    this.responseStatus = statusCode;
    this.responseBody = body;
  }

  ReservationMutationResult result() {
    if (responseStatus == null || responseBody == null) {
      throw new IllegalStateException("Mutation result is incomplete");
    }
    return new ReservationMutationResult(responseStatus, responseBody);
  }
}
