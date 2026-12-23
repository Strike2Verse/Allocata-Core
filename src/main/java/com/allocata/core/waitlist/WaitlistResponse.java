package com.allocata.core.waitlist;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A buyer's entry on a waitlist as the API shows it. The place is only there while the buyer is
 * WAITING; a promoted buyer has left the line, so the field is left out.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WaitlistResponse(
		UUID id,
		@JsonProperty("event_id") UUID eventId,
		Long position,
		WaitlistStatus status) {

	static WaitlistResponse from(WaitlistJoin join) {
		WaitlistEntry entry = join.entry();
		Long position = entry.getStatus() == WaitlistStatus.WAITING ? join.position() : null;
		return new WaitlistResponse(entry.getId(), entry.getEventId(), position, entry.getStatus());
	}
}
