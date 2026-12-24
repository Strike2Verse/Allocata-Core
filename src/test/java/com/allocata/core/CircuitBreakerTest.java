package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.allocata.core.breaker.CircuitBreaker;

/**
 * The first part of the circuit breaker: calls go through, a failure reaches the caller and is
 * counted, and only the latest calls are remembered. No database or Spring is needed.
 */
class CircuitBreakerTest {

	private static final int WINDOW = 20;

	@Test
	void aCallReturnsItsResultAndCountsAsASuccess() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW);

		String answer = breaker.call(() -> "sent");

		assertThat(answer).isEqualTo("sent");
		assertThat(breaker.recentCalls()).isEqualTo(1);
		assertThat(breaker.recentFailures()).isZero();
	}

	@Test
	void aFailureReachesTheCallerAndIsCounted() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW);
		IllegalStateException down = new IllegalStateException("the provider is down");

		assertThatThrownBy(() -> breaker.call(() -> {
			throw down;
		})).isSameAs(down);

		assertThat(breaker.recentCalls()).isEqualTo(1);
		assertThat(breaker.recentFailures()).isEqualTo(1);
	}

	@Test
	void onlyTheLatestCallsAreRemembered() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW);
		for (int i = 0; i < 5; i++) {
			fail(breaker);
		}
		assertThat(breaker.recentFailures()).isEqualTo(5);

		// 20 good calls push all 5 old failures out of the window of 20.
		for (int i = 0; i < WINDOW; i++) {
			breaker.call(() -> "sent");
		}

		assertThat(breaker.recentCalls()).isEqualTo(WINDOW);
		assertThat(breaker.recentFailures()).isZero();
	}

	@Test
	void theWindowCountsFailuresAmongTheLatestCallsOnly() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", 4);
		breaker.call(() -> "sent");
		fail(breaker);
		fail(breaker);
		breaker.call(() -> "sent");
		assertThat(breaker.recentFailures()).isEqualTo(2);

		// The window holds 4 calls, so this pushes out the first one, a success. Two failures remain.
		fail(breaker);
		assertThat(breaker.recentCalls()).isEqualTo(4);
		assertThat(breaker.recentFailures()).isEqualTo(3);

		// And this pushes out the first failure.
		breaker.call(() -> "sent");
		assertThat(breaker.recentFailures()).isEqualTo(2);
	}

	@Test
	void aWindowOfNoCallsMakesNoSense() {
		assertThatThrownBy(() -> new CircuitBreaker("fake-provider", 0)).isInstanceOf(IllegalArgumentException.class);
	}

	private static void fail(CircuitBreaker breaker) {
		assertThatThrownBy(() -> breaker.call(() -> {
			throw new IllegalStateException("the provider is down");
		})).isInstanceOf(IllegalStateException.class);
	}
}
