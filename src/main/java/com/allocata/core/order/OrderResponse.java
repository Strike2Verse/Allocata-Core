package com.allocata.core.order;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * An order as the API shows it. While paying does not exist yet, the order stays PENDING and
 * the seat is only kept until the hold ends, so {@code expires_at} is the hold's expiry.
 */
public record OrderResponse(
		UUID id,
		@JsonProperty("hold_id") UUID holdId,
		@JsonProperty("seat_id") UUID seatId,
		@JsonProperty("price_cents") int priceCents,
		OrderStatus status,
		@JsonProperty("expires_at") Instant expiresAt) {

	static OrderResponse from(Order order, Instant holdExpiresAt) {
		return new OrderResponse(order.getId(), order.getHoldId(), order.getSeatId(), order.getPriceCents(),
				order.getStatus(), holdExpiresAt);
	}
}
