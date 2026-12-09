package dev.komeil.boka.reservation;

import dev.komeil.boka.identity.Role;
import dev.komeil.boka.identity.UserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
public class ReservationCancellationRequestService {
  private static final String OPERATION = "reservation.cancel.v1";
  private final UserRepository users;
  private final ReservationRepository reservations;
  private final IdempotencyRepository requests;
  private final ReservationCancellationService cancellations;
  private final ObjectMapper mapper;

  public ReservationCancellationRequestService(
      UserRepository users,
      ReservationRepository reservations,
      IdempotencyRepository requests,
      ReservationCancellationService cancellations,
      ObjectMapper mapper) {
    this.users = users;
    this.reservations = reservations;
    this.requests = requests;
    this.cancellations = cancellations;
    this.mapper = mapper;
  }

  @PreAuthorize("hasRole('CUSTOMER') and #customerUsername == authentication.name")
  @Transactional(timeout = 10)
  public ReservationMutationResult cancel(UUID reservationId, String key, String customerUsername) {
    var customer =
        users
            .findByUsername(customerUsername)
            .filter(user -> user.isEnabled() && user.getRole() == Role.CUSTOMER)
            .orElseThrow(() -> new AccessDeniedException("An enabled customer is required"));
    // Authorize the requested resource before returning any stored response.
    reservations
        .findSlotIdByIdAndCustomerId(reservationId, customer.getId())
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Reservation not found"));
    IdempotencyKey requestKey;
    try {
      requestKey = new IdempotencyKey(key);
    } catch (IllegalArgumentException exception) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, exception.getMessage());
    }
    var hash = fingerprint(reservationId);
    var inserted =
        requests.claim(UUID.randomUUID(), customer.getId(), OPERATION, requestKey.value(), hash);
    var record =
        requests
            .findByActorIdAndOperationAndRequestKey(customer.getId(), OPERATION, requestKey.value())
            .orElseThrow(() -> new IllegalStateException("Cancellation request was not recorded"));
    if (!record.matches(hash)) {
      throw new ReservationConflictException(
          "Idempotency-Key was already used for a different request");
    }
    if (inserted == 0) return record.result();
    var cancelled = cancellations.cancel(reservationId, customerUsername);
    record.complete(cancelled.id(), 200, mapper.writeValueAsString(cancelled));
    requests.flush();
    return record.result();
  }

  private String fingerprint(UUID reservationId) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(
                      (OPERATION + "\nreservationId=" + reservationId)
                          .getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is required for request fingerprints", exception);
    }
  }
}
