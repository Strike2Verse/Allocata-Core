package com.allocata.core.hold;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/** A hold as the API shows it. */
public record HoldResponse(
		UUID id,
		@JsonProperty("seat_id") UUID seatId,
		@JsonProperty("expires_at") Instant expiresAt,
		HoldStatus status) {

	static HoldResponse from(SeatHold hold) {
		return new HoldResponse(hold.getId(), hold.getSeatId(), hold.getExpiresAt(), hold.getStatus());
	}
}
