package dev.komeil.boka.reservation;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReservationConfirmationService {
  private final JdbcTemplate jdbc;
  private final OwnedReservationLock ownedReservations;
  private final ReservationRepository reservations;

  public ReservationConfirmationService(
      OwnedReservationLock ownedReservations,
      ReservationRepository reservations,
      JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    this.ownedReservations = ownedReservations;
    this.reservations = reservations;
  }

  @PreAuthorize("hasRole('CUSTOMER') and #customerUsername == authentication.name")
  @Transactional(timeout = 10)
  public ReservationResponse confirm(UUID reservationId, String customerUsername) {
    var locked = ownedReservations.lock(reservationId, customerUsername);
    var reservation = locked.reservation();
    if (reservation.getStatus() == ReservationStatus.HELD
        && Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM slot_prices WHERE slot_id = ?)",
                Boolean.class,
                reservation.getSlotId()))) {
      throw new ReservationConflictException("Priced reservations require verified payment");
    }
    reservation.confirm(reservations.currentDatabaseTime(), locked.slotStartsAt());
    reservations.flush();
    return ReservationResponse.from(reservation);
  }
}
