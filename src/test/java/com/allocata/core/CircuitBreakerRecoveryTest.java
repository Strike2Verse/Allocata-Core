package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.allocata.core.breaker.BreakerState;
import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitOpenException;

/**
 * How an open breaker comes back: it waits for the cooldown, lets one canary call through, and
 * closes if the canary works or opens again if it fails. A clock that tests move by hand replaces
 * real waiting, so nothing here sleeps.
 */
class CircuitBreakerRecoveryTest {

	private static final int WINDOW = 20;
	private static final Duration COOLDOWN = Duration.ofSeconds(30);

	private final MovableClock clock = new MovableClock();
	private final CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW, COOLDOWN, clock);

	@Test
	void anOpenBreakerKeepsRefusingUntilTheCooldownIsOver() {
		openTheBreaker();
		AtomicInteger realCalls = new AtomicInteger();

		clock.advance(COOLDOWN.minusSeconds(1));
		assertThatThrownBy(() -> breaker.call(() -> realCalls.incrementAndGet()))
				.isInstanceOf(CircuitOpenException.class);

		assertThat(realCalls).hasValue(0);
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
	}

	@Test
	void afterTheCooldownTheNextCallIsTheCanaryAndReallyRuns() {
		openTheBreaker();
		clock.advance(COOLDOWN);

		BreakerState stateDuringTheCall = breaker.call(breaker::state);

		// The call was made, and while it ran the breaker was half open.
		assertThat(stateDuringTheCall).isEqualTo(BreakerState.HALF_OPEN);
	}

	@Test
	void aCanaryThatWorksClosesTheBreakerWithACleanMemory() {
		openTheBreaker();
		clock.advance(COOLDOWN);

		assertThat(breaker.call(() -> "sent")).isEqualTo("sent");

		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
		assertThat(breaker.recentCalls()).isZero();
		assertThat(breaker.recentFailures()).isZero();
		// Normal calls go through again.
		assertThat(breaker.call(() -> "sent again")).isEqualTo("sent again");
	}

	@Test
	void aCanaryThatFailsOpensTheBreakerAgainAndTheCooldownStartsOver() {
		openTheBreaker();
		clock.advance(COOLDOWN);

		assertThatThrownBy(() -> breaker.call(() -> {
			throw new IllegalStateException("still down");
		})).isInstanceOf(IllegalStateException.class).hasMessage("still down");
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);

		// The old cooldown does not count any more: 29 seconds after the failed canary is too early.
		clock.advance(COOLDOWN.minusSeconds(1));
		assertThatThrownBy(() -> breaker.call(() -> "sent")).isInstanceOf(CircuitOpenException.class);

		// One more second and the next canary is allowed.
		clock.advance(Duration.ofSeconds(1));
		assertThat(breaker.call(() -> "sent")).isEqualTo("sent");
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
	}

	@Test
	void aBreakerThatClosedAgainNeedsAFullNewWindowOfFailuresToOpen() {
		openTheBreaker();
		clock.advance(COOLDOWN);
		breaker.call(() -> "sent");

		// 19 failures in a row are not enough to judge, as for a new breaker.
		for (int i = 0; i < WINDOW - 1; i++) {
			fail();
		}
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);

		fail();
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
	}

	private void openTheBreaker() {
		for (int i = 0; i < WINDOW; i++) {
			fail();
		}
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
	}

	private void fail() {
		assertThatThrownBy(() -> breaker.call(() -> {
			throw new IllegalStateException("the provider is down");
		})).isInstanceOf(IllegalStateException.class);
	}

	/** A clock that only moves when a test says so. */
	private static class MovableClock extends Clock {

		private Instant now = Instant.parse("2030-01-01T00:00:00Z");

		void advance(Duration time) {
			now = now.plus(time);
		}

		@Override
		public Instant instant() {
			return now;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}
	}
}
