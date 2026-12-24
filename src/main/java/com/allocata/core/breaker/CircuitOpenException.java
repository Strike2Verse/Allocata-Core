package com.allocata.core.breaker;

/**
 * Thrown by an open breaker instead of making the call. It means "the service has been failing, so
 * we did not even try". The caller can skip the work, queue it for later, or use a fallback.
 */
public class CircuitOpenException extends RuntimeException {

	public CircuitOpenException(String breakerName) {
		super("The circuit breaker '" + breakerName + "' is open, so the call was not made");
	}
}
