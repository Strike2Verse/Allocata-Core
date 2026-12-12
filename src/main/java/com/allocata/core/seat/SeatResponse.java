package com.allocata.core.seat;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/** A seat as the API shows it. The tenant and the locking version stay inside the server. */
public record SeatResponse(
		UUID id,
		String label,
		@JsonProperty("price_cents") int priceCents,
		SeatStatus status) {

	static SeatResponse from(Seat seat) {
		return new SeatResponse(seat.getId(), seat.getLabel(), seat.getPriceCents(), seat.getStatus());
	}
}
