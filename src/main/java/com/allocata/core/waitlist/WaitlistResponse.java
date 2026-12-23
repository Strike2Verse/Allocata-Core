package com.allocata.core.waitlist;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/** A place on a waitlist as the API shows it. */
public record WaitlistResponse(
		UUID id,
		@JsonProperty("event_id") UUID eventId,
		long position,
		WaitlistStatus status) {

	static WaitlistResponse from(WaitlistJoin join) {
		WaitlistEntry entry = join.entry();
		return new WaitlistResponse(entry.getId(), entry.getEventId(), join.position(), entry.getStatus());
	}
}
