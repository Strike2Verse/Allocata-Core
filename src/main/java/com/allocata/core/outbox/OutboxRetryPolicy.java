package com.allocata.core.outbox;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * When the relay tries a failed event again, and when it gives up. The wait doubles with each
 * failed attempt, from {@code retry-delay} up to {@code retry-max-delay}, and the event becomes
 * FAILED once it has failed {@code max-attempts} times. With the defaults that is 5 s, 10 s,
 * 20 s and 40 s between five attempts.
 */
@Component
public class OutboxRetryPolicy {

	private final int maxAttempts;
	private final Duration initialDelay;
	private final Duration maxDelay;

	public OutboxRetryPolicy(@Value("${allocata.outbox.max-attempts:5}") int maxAttempts,
			@Value("${allocata.outbox.retry-delay:5s}") Duration initialDelay,
			@Value("${allocata.outbox.retry-max-delay:5m}") Duration maxDelay) {
		this.maxAttempts = maxAttempts;
		this.initialDelay = initialDelay;
		this.maxDelay = maxDelay;
	}

	/** True when an event that has failed this many times must not be tried again. */
	public boolean isExhausted(int failedAttempts) {
		return failedAttempts >= maxAttempts;
	}

	/** How long to wait after the given number of failed attempts (1 for the first failure). */
	public Duration delayAfter(int failedAttempts) {
		Duration delay = initialDelay;
		for (int i = 1; i < failedAttempts; i++) {
			delay = delay.multipliedBy(2);
			if (delay.compareTo(maxDelay) >= 0) {
				return maxDelay;
			}
		}
		return delay.compareTo(maxDelay) > 0 ? maxDelay : delay;
	}
}
