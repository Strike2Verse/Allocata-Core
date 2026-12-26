package com.allocata.core.telemetry;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * What the live stream shows about one event: its type, its id, a time and the correlation id of whatever caused it.
 * It has no payload, name, email or user id, on purpose. The tenant is not a part of it either: the
 * {@link TelemetryBus} uses the tenant to choose who receives the event.
 *
 * @param type          the event type, like {@code HOLD_CREATED}
 * @param eventId       the id of the outbox event, or null
 * @param time          when the app received the event for the stream
 * @param correlationId the correlation id of the request or run that caused it, or null
 */
public record TelemetryEvent(String type, @JsonProperty("event_id") String eventId, Instant time,
		@JsonProperty("correlation_id") String correlationId) {
}
