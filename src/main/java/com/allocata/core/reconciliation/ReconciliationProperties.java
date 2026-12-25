package com.allocata.core.reconciliation;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Settings for the reconciliation job, read from {@code allocata.reconciliation.*} in application.yml. Settings
 * that make no sense stop the app from starting, instead of failing later on the first run.
 *
 * <p>The job itself reads the same two names in its {@code @Scheduled} line, and they are kept here so they
 * are checked and written down in one place.
 */
@Component
@ConfigurationProperties(prefix = "allocata.reconciliation")
public class ReconciliationProperties {

	/** How long the job waits after the app starts before its first run. */
	private Duration initialDelay = Duration.ofMinutes(1);

	/** How long the job waits between the end of one run and the start of the next. */
	private Duration delay = Duration.ofHours(1);

	@PostConstruct
	public void check() {
		if (initialDelay == null || initialDelay.isNegative()) {
			throw new IllegalArgumentException("allocata.reconciliation.initial-delay must not be negative");
		}
		if (delay == null || delay.isZero() || delay.isNegative()) {
			throw new IllegalArgumentException("allocata.reconciliation.delay must be longer than zero");
		}
	}

	public Duration getInitialDelay() {
		return initialDelay;
	}

	public void setInitialDelay(Duration initialDelay) {
		this.initialDelay = initialDelay;
	}

	public Duration getDelay() {
		return delay;
	}

	public void setDelay(Duration delay) {
		this.delay = delay;
	}

}
