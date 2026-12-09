package dev.komeil.boka.reservation;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.security.Principal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MyReservationsController {
  private final ReservationReadService reservations;

  public MyReservationsController(ReservationReadService reservations) {
    this.reservations = reservations;
  }

  @GetMapping("/api/v1/me/reservations")
  ReservationPage list(
      Principal customer,
      @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
    return reservations.list(customer.getName(), page, size);
  }
}
