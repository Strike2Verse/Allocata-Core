package com.allocata.core.breaker;

import java.util.function.Supplier;

/**
 * Wraps calls to a service that can fail, such as an email provider, and remembers how the last
 * calls went. When more than half of the remembered calls failed, the breaker opens. While it is
 * open, a call fails at once with {@link CircuitOpenException} and the real call is not made.
 * Closing again after a cooldown comes in the next step.
 *
 * <p>A call that throws a {@link RuntimeException} counts as a failure and the exception goes on to
 * the caller unchanged. Anything else counts as a success. The breaker only judges a full window,
 * so a few early failures can never open it.
 */
public class CircuitBreaker {

	private final String name;
	private final CallWindow window;
	private final int windowSize;
	/** Guarded by {@code synchronized (window)}, like the window itself. */
	private BreakerState state = BreakerState.CLOSED;

	/**
	 * @param name       tells breakers apart in logs, for example "notification"
	 * @param windowSize how many of the latest calls are remembered
	 */
	public CircuitBreaker(String name, int windowSize) {
		this.name = name;
		this.window = new CallWindow(windowSize);
		this.windowSize = windowSize;
	}

	/**
	 * Runs the call and records how it went.
	 *
	 * @throws CircuitOpenException if the breaker is open; the call is not made and not counted
	 */
	public <T> T call(Supplier<T> call) {
		synchronized (window) {
			if (state == BreakerState.OPEN) {
				throw new CircuitOpenException(name);
			}
		}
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

	public BreakerState state() {
		synchronized (window) {
			return state;
		}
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
			if (state != BreakerState.CLOSED) {
				// The breaker opened while this call was running. Its outcome is old news now.
				return;
			}
			window.record(success);
			boolean full = window.size() == windowSize;
			// failures * 2 > size means "more than half". Exactly half does not open it.
			if (full && window.failures() * 2 > windowSize) {
				state = BreakerState.OPEN;
			}
		}
	}
}
