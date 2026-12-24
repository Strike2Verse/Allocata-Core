package com.allocata.core.breaker;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Makes the circuit breakers, one for each service that can fail, for example "notification".
 * Asking twice for the same name gives the same breaker, because the breaker is the memory of how
 * that service is doing and every caller of the service must share it. The numbers come from
 * {@link BreakerProperties}.
 *
 * <p>Each application instance has its own breakers. They do not share state between instances.
 */
@Component
public class CircuitBreakerFactory {

	private final BreakerProperties settings;
	private final Clock clock;
	private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

	@Autowired
	public CircuitBreakerFactory(BreakerProperties settings) {
		this(settings, Clock.systemUTC());
	}

	/** For tests, which pass a clock they can move by hand. */
	public CircuitBreakerFactory(BreakerProperties settings, Clock clock) {
		this.settings = settings;
		this.clock = clock;
	}

	/** The breaker with this name. It is made on the first request and reused after that. */
	public CircuitBreaker named(String name) {
		return breakers.computeIfAbsent(name, key -> new CircuitBreaker(key, settings.getWindowSize(),
				settings.getFailureRatePercent(), settings.getCooldown(), clock));
	}
}
