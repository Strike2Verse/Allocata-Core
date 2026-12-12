package com.allocata.core.seat;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * The body of {@code POST /admin/events/{id}/seats}. The event comes from the URL and the
 * tenant from the login token. The price is an {@code Integer} so that a missing price stays
 * missing, instead of silently becoming a free seat.
 */
public record CreateSeatRequest(
		@NotBlank @Size(max = 20) String label,
		@NotNull @PositiveOrZero @JsonProperty("price_cents") Integer priceCents) {
}
