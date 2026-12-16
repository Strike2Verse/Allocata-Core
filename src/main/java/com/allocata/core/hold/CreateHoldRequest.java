package com.allocata.core.hold;

import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.constraints.NotNull;

/**
 * The body of {@code POST /events/{eventId}/holds}. The event comes from the URL, and the buyer
 * and tenant from the login token, so the seat is the only thing the caller chooses.
 */
public record CreateHoldRequest(@NotNull @JsonProperty("seat_id") UUID seatId) {
}
