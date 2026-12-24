package com.allocata.core.breaker;

/**
 * The three states of a circuit breaker, named after the switch in a fuse box.
 * <ul>
 * <li>CLOSED: calls go through, as normal.</li>
 * <li>OPEN: the service keeps failing, so calls are refused at once without trying it.</li>
 * <li>HALF_OPEN: after a wait, one careful trial call is let through to see if the service is back.</li>
 * </ul>
 */
public enum BreakerState {
	CLOSED,
	OPEN,
	HALF_OPEN
}
