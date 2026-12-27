package com.allocata.core.stats;

import com.allocata.core.breaker.BreakerState;

/**
 * The state of the notification circuit breaker at the moment of the request. It is the breaker of this instance of
 * the app, shared by all tenants.
 *
 * @param state CLOSED when calls go through, OPEN when they are refused, HALF_OPEN while one test call is running
 */
public record BreakerStateResponse(BreakerState state) {
}
