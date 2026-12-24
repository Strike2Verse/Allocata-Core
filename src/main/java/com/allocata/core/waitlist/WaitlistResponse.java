package com.allocata.core.waitlist;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A buyer's entry on a waitlist as the API shows it. The place is only there while the buyer is
 * WAITING; a promoted buyer has left the line, so the field is left out. A promoted buyer who
 * holds the freed seat also gets the hold, to check out with before {@code expires_at}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WaitlistResponse(
		UUID id,
		@JsonProperty("event_id") UUID eventId,
		Long position,
		WaitlistStatus status,
		@JsonProperty("hold_id") UUID holdId,
		@JsonProperty("expires_at") Instant expiresAt) {

	static WaitlistResponse from(WaitlistJoin join) {
		WaitlistEntry entry = join.entry();
		Long position = entry.getStatus() == WaitlistStatus.WAITING ? join.position() : null;
		return new WaitlistResponse(entry.getId(), entry.getEventId(), position, entry.getStatus(), null, null);
	}

	static WaitlistResponse from(WaitlistPlace place) {
		WaitlistEntry entry = place.entry();
		Long position = entry.getStatus() == WaitlistStatus.WAITING ? place.position() : null;
		UUID holdId = place.hold() == null ? null : place.hold().getId();
		Instant expiresAt = place.hold() == null ? null : place.hold().getExpiresAt();
		return new WaitlistResponse(entry.getId(), entry.getEventId(), position, entry.getStatus(), holdId, expiresAt);
	}
}
