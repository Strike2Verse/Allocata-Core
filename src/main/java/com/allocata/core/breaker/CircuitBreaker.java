package com.allocata.core.breaker;

import java.util.function.Supplier;

/**
 * Wraps calls to a service that can fail, such as an email provider, and remembers how the last
 * calls went. This is the first part of the breaker: it only passes calls through and keeps the
 * count. Opening when too many calls fail comes in the next step.
 *
 * <p>A call that throws a {@link RuntimeException} counts as a failure and the exception goes on to
 * the caller unchanged. Anything else counts as a success.
 */
public class CircuitBreaker {

	private final String name;
	private final CallWindow window;

	/**
	 * @param name       tells breakers apart in logs, for example "notification"
	 * @param windowSize how many of the latest calls are remembered
	 */
	public CircuitBreaker(String name, int windowSize) {
		this.name = name;
		this.window = new CallWindow(windowSize);
	}

	/** Runs the call and records how it went. */
	public <T> T call(Supplier<T> call) {
		T result;
		try {
			result = call.get();
		}
		catch (RuntimeException e) {
			record(false);
			throw e;
		}
		record(true);
		return result;
	}

	public String name() {
		return name;
	}

	/** How many recent calls are remembered. */
	public int recentCalls() {
		synchronized (window) {
			return window.size();
		}
	}

	/** How many of the remembered calls failed. */
	public int recentFailures() {
		synchronized (window) {
			return window.failures();
		}
	}

	private void record(boolean success) {
		synchronized (window) {
			window.record(success);
		}
	}
}
