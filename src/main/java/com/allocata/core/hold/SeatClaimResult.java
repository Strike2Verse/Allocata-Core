package com.allocata.core.hold;

/**
 * Outcome of trying to claim one seat in Redis. Callers read these names instead of the
 * raw numbers returned by the Lua script.
 */
public enum SeatClaimResult {
	CLAIMED,
	SEAT_NOT_FREE,
	ALREADY_HOLDING
}
