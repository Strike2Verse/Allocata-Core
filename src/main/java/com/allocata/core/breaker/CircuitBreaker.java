package com.allocata.core.breaker;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps calls to a service that can fail, such as an email provider, and remembers how the last
 * calls went.
 *
 * <ul>
 * <li>CLOSED: calls go through. When more than the allowed share of the remembered calls failed
 * (half by default), the breaker opens.</li>
 * <li>OPEN: a call fails at once with {@link CircuitOpenException} and the real call is not made.
 * This lasts for the cooldown.</li>
 * <li>HALF_OPEN: after the cooldown, one call is let through as a test, called the canary. If it
 * works, the breaker closes. If it fails, the breaker opens again and the cooldown starts over.
 * Every other call is refused while the canary is running.</li>
 * </ul>
 *
 * <p>A call that throws a {@link RuntimeException} counts as a failure and the exception goes on to
 * the caller unchanged. Anything else counts as a success. The breaker only judges a full window,
 * so a few early failures can never open it.
 *
 * <p>The cooldown is measured when a call arrives. Nothing runs in the background, so
 * {@link #state()} says OPEN until the first call after the cooldown.
 *
 * <p>Every change of state is logged with the breaker name and the counts. The log never holds the
 * arguments, results or exception messages of the calls, because they may be personal data.
 */
public class CircuitBreaker {

	private static final Logger log = LoggerFactory.getLogger(CircuitBreaker.class);

	/** How long an open breaker refuses calls before it lets a canary through. */
	public static final Duration DEFAULT_COOLDOWN = Duration.ofSeconds(30);

	/** The breaker opens when more than this share of the remembered calls failed. */
	public static final int DEFAULT_FAILURE_RATE_PERCENT = 50;

	private final String name;
	private final CallWindow window;
	private final int windowSize;
	private final int failureRatePercent;
	private final Duration cooldown;
	private final Clock clock;
	/** The two fields below are guarded by {@code synchronized (window)}, like the window itself. */
	private BreakerState state = BreakerState.CLOSED;
	private Instant openedAt;

	/**
	 * A breaker with the default failure rate and cooldown and the real clock.
	 *
	 * @param name       tells breakers apart in logs, for example "notification"
	 * @param windowSize how many of the latest calls are remembered
	 */
	public CircuitBreaker(String name, int windowSize) {
		this(name, windowSize, DEFAULT_COOLDOWN, Clock.systemUTC());
	}

	/** A breaker with the default failure rate. */
	public CircuitBreaker(String name, int windowSize, Duration cooldown, Clock clock) {
		this(name, windowSize, DEFAULT_FAILURE_RATE_PERCENT, cooldown, clock);
	}

	/**
	 * @param failureRatePercent the breaker opens when more than this percent of the remembered
	 *                           calls failed, from 1 to 99
	 * @param cooldown           how long the breaker stays open before it lets a canary through
	 * @param clock              tells the time; a test passes a clock it can move by hand
	 */
	public CircuitBreaker(String name, int windowSize, int failureRatePercent, Duration cooldown, Clock clock) {
		checkSettings(windowSize, failureRatePercent, cooldown);
		this.name = name;
		this.window = new CallWindow(windowSize);
		this.windowSize = windowSize;
		this.failureRatePercent = failureRatePercent;
		this.cooldown = cooldown;
		this.clock = clock;
	}

	/** Refuses settings that make no sense, with a message that names the setting. */
	static void checkSettings(int windowSize, int failureRatePercent, Duration cooldown) {
		if (windowSize < 1) {
			throw new IllegalArgumentException("The breaker window must remember at least one call, not " + windowSize);
		}
		// 0 would open it on any failure, and 100 could never be passed, so it would never open.
		if (failureRatePercent < 1 || failureRatePercent > 99) {
			throw new IllegalArgumentException(
					"The breaker failure rate must be from 1 to 99 percent, not " + failureRatePercent);
		}
		if (cooldown == null || cooldown.isZero() || cooldown.isNegative()) {
			throw new IllegalArgumentException("The breaker cooldown must be greater than zero");
		}
	}

	/**
	 * Runs the call and records how it went.
	 *
	 * @throws CircuitOpenException if the breaker is open, or a canary is already running; the call
	 *                              is not made and not counted
	 */
	public <T> T call(Supplier<T> call) {
		boolean canary = admit();
		T result;
		try {
			result = call.get();
		}
		catch (RuntimeException e) {
			record(false, canary);
			throw e;
		}
		catch (Error e) {
			// Not a normal failure, but a canary that never reports would leave the breaker stuck.
			if (canary) {
				record(false, true);
			}
			throw e;
		}
		record(true, canary);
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

	/**
	 * Decides if a call may run. Returns true if this call is the canary, false for a normal call,
	 * and throws if the call must be refused.
	 */
	private boolean admit() {
		synchronized (window) {
			switch (state) {
				case CLOSED:
					return false;
				case OPEN:
					if (clock.instant().isBefore(openedAt.plus(cooldown))) {
						throw new CircuitOpenException(name);
					}
					// The cooldown is over. This call is the canary; the lock makes sure only one is.
					state = BreakerState.HALF_OPEN;
					log.info("Circuit breaker '{}' is half open: the cooldown is over, one test call goes through", name);
					return true;
				default:
					// HALF_OPEN: the canary is still running.
					throw new CircuitOpenException(name);
			}
		}
	}

	private void record(boolean success, boolean canary) {
		synchronized (window) {
			if (canary) {
				if (success) {
					// The service is back. Start with a clean memory, so old failures do not count.
					window.clear();
					state = BreakerState.CLOSED;
					log.info("Circuit breaker '{}' closed: the test call worked", name);
				}
				else {
					open();
					log.warn("Circuit breaker '{}' opened again: the test call failed", name);
				}
				return;
			}
			if (state != BreakerState.CLOSED) {
				// The breaker opened while this call was running. Its outcome is old news now.
				return;
			}
			window.record(success);
			boolean full = window.size() == windowSize;
			// For 50 percent of 20 calls, 10 failures do not open it and 11 do.
			if (full && window.failures() * 100 > failureRatePercent * windowSize) {
				open();
				log.warn("Circuit breaker '{}' opened: {} of the last {} calls failed", name, window.failures(),
						window.size());
			}
		}
	}

	/** Must be called while holding the lock. */
	private void open() {
		state = BreakerState.OPEN;
		openedAt = clock.instant();
	}
}
