package dev.komeil.boka.reservation;

import dev.komeil.boka.identity.AppUser;
import dev.komeil.boka.identity.Role;
import dev.komeil.boka.identity.UserRepository;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ReservationReadService {
  private final UserRepository users;
  private final ReservationRepository reservations;

  public ReservationReadService(UserRepository users, ReservationRepository reservations) {
    this.users = users;
    this.reservations = reservations;
  }

  @PreAuthorize("hasRole('CUSTOMER') and #customerUsername == authentication.name")
  @Transactional(readOnly = true, timeout = 10)
  public ReservationResponse read(UUID reservationId, String customerUsername) {
    var customer = customer(customerUsername);
    return reservations
        .findByIdAndCustomerId(reservationId, customer.getId())
        .map(ReservationResponse::from)
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Reservation not found"));
  }

  @PreAuthorize("hasRole('CUSTOMER') and #customerUsername == authentication.name")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 10)
  public ReservationPage list(String customerUsername, int page, int size) {
    var customer = customer(customerUsername);
    var result =
        reservations.findByCustomerId(
            customer.getId(),
            PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id")));
    return new ReservationPage(
        result.getContent().stream().map(ReservationResponse::from).toList(),
        result.getNumber(),
        result.getSize(),
        result.getTotalElements(),
        result.getTotalPages());
  }

  private AppUser customer(String customerUsername) {
    return users
        .findByUsername(customerUsername)
        .filter(user -> user.isEnabled() && user.getRole() == Role.CUSTOMER)
        .orElseThrow(() -> new AccessDeniedException("An enabled customer is required"));
  }
}
