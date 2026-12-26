package com.allocata.core.chaos;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonProperty;

/** One fault that is on, and when it ends by itself. */
public record FaultResponse(FaultType fault, @JsonProperty("ends_at") Instant endsAt) {
}
