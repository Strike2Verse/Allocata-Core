package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.allocata.core.outbox.OutboxRetryPolicy;

/** The waits and the limit of the relay's retries. Plain Java, no Spring and no database. */
class OutboxRetryPolicyTest {

	private final OutboxRetryPolicy policy = new OutboxRetryPolicy(5, Duration.ofSeconds(5), Duration.ofMinutes(5));

	@Test
	void theWaitDoublesWithEveryFailedAttempt() {
		assertThat(policy.delayAfter(1)).isEqualTo(Duration.ofSeconds(5));
		assertThat(policy.delayAfter(2)).isEqualTo(Duration.ofSeconds(10));
		assertThat(policy.delayAfter(3)).isEqualTo(Duration.ofSeconds(20));
		assertThat(policy.delayAfter(4)).isEqualTo(Duration.ofSeconds(40));
	}

	@Test
	void theWaitNeverGoesAboveTheMaximum() {
		OutboxRetryPolicy capped = new OutboxRetryPolicy(50, Duration.ofSeconds(5), Duration.ofSeconds(30));

		assertThat(capped.delayAfter(3)).isEqualTo(Duration.ofSeconds(20));
		assertThat(capped.delayAfter(4)).isEqualTo(Duration.ofSeconds(30));
		assertThat(capped.delayAfter(40)).isEqualTo(Duration.ofSeconds(30));
	}

	@Test
	void anEventIsGivenUpOnAfterTheFifthFailedAttempt() {
		assertThat(policy.isExhausted(4)).isFalse();
		assertThat(policy.isExhausted(5)).isTrue();
		assertThat(policy.isExhausted(6)).isTrue();
	}
}
