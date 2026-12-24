package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.allocata.core.breaker.BreakerState;
import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitOpenException;

/**
 * The circuit breaker so far: calls go through, a failure reaches the caller and is counted, only
 * the latest calls are remembered, and too many failures open the breaker so calls fail fast.
 * No database or Spring is needed.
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
		// Half of 6 is 3, so up to 3 failures keep the breaker closed and the test can keep calling.
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", 6);
		breaker.call(() -> "sent");
		fail(breaker);
		fail(breaker);
		breaker.call(() -> "sent");
		breaker.call(() -> "sent");
		breaker.call(() -> "sent");
		assertThat(breaker.recentFailures()).isEqualTo(2);

		// The window holds 6 calls, so this pushes out the first one, a success. Three failures now.
		fail(breaker);
		assertThat(breaker.recentCalls()).isEqualTo(6);
		assertThat(breaker.recentFailures()).isEqualTo(3);

		// And this pushes out the first failure.
		breaker.call(() -> "sent");
		assertThat(breaker.recentFailures()).isEqualTo(2);
	}

	@Test
	void aWindowOfNoCallsMakesNoSense() {
		assertThatThrownBy(() -> new CircuitBreaker("fake-provider", 0)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void moreThanHalfOfTwentyCallsFailingOpensTheBreaker() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW);
		for (int i = 0; i < 11; i++) {
			fail(breaker);
		}
		// Only 11 calls are remembered so far, so there is not enough to judge.
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);

		for (int i = 0; i < 9; i++) {
			breaker.call(() -> "sent");
		}

		// 20 calls, 11 of them failed: more than half.
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
	}

	@Test
	void exactlyHalfFailingKeepsTheBreakerClosed() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW);
		for (int i = 0; i < 10; i++) {
			fail(breaker);
		}
		for (int i = 0; i < 10; i++) {
			breaker.call(() -> "sent");
		}

		assertThat(breaker.recentCalls()).isEqualTo(WINDOW);
		assertThat(breaker.recentFailures()).isEqualTo(10);
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
	}

	@Test
	void fewerThanTwentyCallsNeverOpenTheBreaker() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW);
		for (int i = 0; i < WINDOW - 1; i++) {
			fail(breaker);
		}

		// 19 calls and all 19 failed, but one more call is needed before the breaker will judge.
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
	}

	@Test
	void anOpenBreakerFailsFastWithoutMakingTheCall() {
		CircuitBreaker breaker = openBreaker();
		AtomicInteger realCalls = new AtomicInteger();

		assertThatThrownBy(() -> breaker.call(() -> {
			realCalls.incrementAndGet();
			return "sent";
		})).isInstanceOf(CircuitOpenException.class).hasMessageContaining("fake-provider");

		assertThat(realCalls).hasValue(0);
	}

	@Test
	void aRefusedCallIsNotCountedAsAFailure() {
		CircuitBreaker breaker = openBreaker();
		int failuresBefore = breaker.recentFailures();

		for (int i = 0; i < 5; i++) {
			assertThatThrownBy(() -> breaker.call(() -> "sent")).isInstanceOf(CircuitOpenException.class);
		}

		assertThat(breaker.recentFailures()).isEqualTo(failuresBefore);
		assertThat(breaker.recentCalls()).isEqualTo(WINDOW);
	}

	/** A breaker that has seen 20 failed calls out of 20. */
	private static CircuitBreaker openBreaker() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW);
		for (int i = 0; i < WINDOW; i++) {
			fail(breaker);
		}
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
		return breaker;
	}

	private static void fail(CircuitBreaker breaker) {
		assertThatThrownBy(() -> breaker.call(() -> {
			throw new IllegalStateException("the provider is down");
		})).isInstanceOf(IllegalStateException.class);
	}
}
