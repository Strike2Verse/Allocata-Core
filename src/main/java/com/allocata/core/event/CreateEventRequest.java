package com.allocata.core.event;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The body of {@code POST /admin/events}. There is no tenant or status here on purpose: the
 * tenant comes from the login token, and a new event is always a DRAFT.
 */
public record CreateEventRequest(
		String name,
		String venue,
		@JsonProperty("starts_at") Instant startsAt) {
}
