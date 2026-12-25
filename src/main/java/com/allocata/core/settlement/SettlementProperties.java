package com.allocata.core.settlement;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Settings for the settlement job, read from {@code allocata.settlement.*} in application.yml. Settings that
 * make no sense stop the app from starting, instead of failing later on the first run.
 *
 * <p>The job itself reads {@code initial-delay} and {@code delay} from the same names in its
 * {@code @Scheduled} line, and they are kept here so they are checked and written down in one place.
 */
@Component
@ConfigurationProperties(prefix = "allocata.settlement")
public class SettlementProperties {

	/** How long the job waits after the app starts before its first run. */
	private Duration initialDelay = Duration.ofSeconds(30);

	/** How long the job waits between the end of one run and the start of the next. */
	private Duration delay = Duration.ofHours(1);

	/** The platform's share of a day's charges, in percent, from 0 to 100. */
	private int feePercent = 5;

	@PostConstruct
	public void check() {
		if (initialDelay == null || initialDelay.isNegative()) {
			throw new IllegalArgumentException("allocata.settlement.initial-delay must not be negative");
		}
		if (delay == null || delay.isZero() || delay.isNegative()) {
			throw new IllegalArgumentException("allocata.settlement.delay must be longer than zero");
		}
		if (feePercent < 0 || feePercent > 100) {
			throw new IllegalArgumentException("allocata.settlement.fee-percent must be from 0 to 100");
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

	public int getFeePercent() {
		return feePercent;
	}

	public void setFeePercent(int feePercent) {
		this.feePercent = feePercent;
	}

}
