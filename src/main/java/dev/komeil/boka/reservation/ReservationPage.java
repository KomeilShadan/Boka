package dev.komeil.boka.reservation;

import java.util.List;

public record ReservationPage(
    List<ReservationResponse> items, int page, int size, long totalElements, int totalPages) {}
