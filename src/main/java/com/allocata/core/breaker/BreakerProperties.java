package com.allocata.core.breaker;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Settings for the circuit breakers, read from {@code allocata.breaker.*} in application.yml. All
 * breakers made by the {@link CircuitBreakerFactory} use the same numbers. Settings that make no
 * sense stop the app from starting, instead of failing later when the first breaker is made.
 */
@Component
@ConfigurationProperties(prefix = "allocata.breaker")
public class BreakerProperties {

	/** How many of the latest calls the breaker remembers. */
	private int windowSize = 20;

	/** The breaker opens when more than this percent of the remembered calls failed. */
	private int failureRatePercent = CircuitBreaker.DEFAULT_FAILURE_RATE_PERCENT;

	/** How long an open breaker refuses calls before it lets one test call through. */
	private Duration cooldown = CircuitBreaker.DEFAULT_COOLDOWN;

	@PostConstruct
	public void check() {
		CircuitBreaker.checkSettings(windowSize, failureRatePercent, cooldown);
	}

	public int getWindowSize() {
		return windowSize;
	}

	public void setWindowSize(int windowSize) {
		this.windowSize = windowSize;
	}

	public int getFailureRatePercent() {
		return failureRatePercent;
	}

	public void setFailureRatePercent(int failureRatePercent) {
		this.failureRatePercent = failureRatePercent;
	}

	public Duration getCooldown() {
		return cooldown;
	}

	public void setCooldown(Duration cooldown) {
		this.cooldown = cooldown;
	}

}
