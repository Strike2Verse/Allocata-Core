package com.allocata.core.seat;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The body of {@code POST /admin/events/{id}/seats}. The event comes from the URL and the
 * tenant from the login token. The price is an {@code Integer} so that a missing price stays
 * missing, instead of silently becoming a free seat.
 */
public record CreateSeatRequest(
		String label,
		@JsonProperty("price_cents") Integer priceCents) {
}
