package com.allocata.core.stats;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The seats of one tenant at the moment of the request.
 *
 * @param freeSeats   seats that can be held now: AVAILABLE, in an event that is on sale
 * @param activeHolds holds that are ACTIVE
 */
public record SeatCountsResponse(@JsonProperty("free_seats") long freeSeats,
		@JsonProperty("active_holds") long activeHolds) {
}
