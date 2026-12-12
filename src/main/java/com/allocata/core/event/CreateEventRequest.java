package com.allocata.core.event;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * The body of {@code POST /admin/events}. There is no tenant or status here on purpose: the
 * tenant comes from the login token, and a new event is always a DRAFT.
 */
public record CreateEventRequest(
		@NotBlank @Size(max = 200) String name,
		@NotBlank @Size(max = 200) String venue,
		@NotNull @Future @JsonProperty("starts_at") Instant startsAt) {
}
