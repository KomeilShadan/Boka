package dev.komeil.boka.payment;

import jakarta.validation.Valid;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/slots/{id}")
public class PriceController {
  private final PriceService prices;

  public PriceController(PriceService prices) {
    this.prices = prices;
  }

  @PostMapping("/prices")
  @ResponseStatus(HttpStatus.CREATED)
  public PriceResponse create(
      @PathVariable UUID id, @Valid @RequestBody PriceRequest request, Principal principal) {
    return prices.create(id, request, principal.getName());
  }

  @GetMapping("/price")
  public PriceResponse read(@PathVariable UUID id) {
    return prices.read(id);
  }
}
