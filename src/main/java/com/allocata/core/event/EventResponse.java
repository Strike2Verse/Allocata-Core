package com.allocata.core.event;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * An event as the API shows it. The entity is not returned directly, so a column added to the
 * table later does not become visible to clients by accident.
 */
public record EventResponse(
		UUID id,
		String name,
		String venue,
		@JsonProperty("starts_at") Instant startsAt,
		EventStatus status) {

	static EventResponse from(Event event) {
		return new EventResponse(event.getId(), event.getName(), event.getVenue(), event.getStartsAt(),
				event.getStatus());
	}
}
