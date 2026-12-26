package com.allocata.core.stats;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * How many messages are in the queues at the moment of the request. These are numbers for the whole system, not for
 * one tenant.
 *
 * @param waiting    messages in the events queue that no consumer has taken yet
 * @param deadLetter messages that failed and wait in the dead-letter queue for a person to look at
 */
public record QueueCountsResponse(long waiting, @JsonProperty("dead_letter") long deadLetter) {
}
