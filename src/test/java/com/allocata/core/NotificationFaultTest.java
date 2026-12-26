package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.allocata.core.breaker.BreakerProperties;
import com.allocata.core.breaker.BreakerState;
import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitBreakerFactory;
import com.allocata.core.breaker.CircuitOpenException;
import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;
import com.allocata.core.notification.FakeNotificationProvider;
import com.allocata.core.notification.Notification;
import com.allocata.core.notification.NotificationException;
import com.allocata.core.notification.NotificationSender;

/**
 * Checks the failing notifications fault with the real sender and circuit breaker. The fault and the breaker share a
 * clock the test moves, so nothing waits and no container is needed. All data here is fake.
 */
class NotificationFaultTest {

	/** A clock that stands still until the test moves it. */
	private static class MovableClock extends Clock {

		private Instant now = Instant.parse("2030-01-01T00:00:00Z");

		void move(Duration time) {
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

	private static final Notification MESSAGE = new Notification("buyer@example.com", "fake subject", "fake text");

	private final MovableClock clock = new MovableClock();
	private final FaultStore faults = new FaultStore(Duration.ofMinutes(5), clock);
	private final FakeNotificationProvider provider = new FakeNotificationProvider(faults);
	private final CircuitBreakerFactory breakers = new CircuitBreakerFactory(new BreakerProperties(), clock);
	private final NotificationSender sender = new NotificationSender(provider, breakers);
	private final CircuitBreaker breaker = breakers.named(NotificationSender.BREAKER_NAME);

	@Test
	void theFaultMakesSendsFailUntilTheBreakerOpens() {
		faults.start(FaultType.FAIL_NOTIFICATIONS, Duration.ofMinutes(1));

		// The breaker judges a full window of 20 calls.
		for (int i = 0; i < 20; i++) {
			assertThatThrownBy(() -> sender.send(MESSAGE)).isInstanceOf(NotificationException.class);
		}

		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
		assertThatThrownBy(() -> sender.send(MESSAGE)).isInstanceOf(CircuitOpenException.class);
		// The refused send never reached the provider.
		assertThat(provider.failedSends()).isEqualTo(20);
		assertThat(provider.totalSent()).isZero();
	}

	@Test
	void afterTheFaultEndsAndTheCooldownPassesMessagesAreSentAgain() {
		faults.start(FaultType.FAIL_NOTIFICATIONS, Duration.ofMinutes(1));
		for (int i = 0; i < 20; i++) {
			assertThatThrownBy(() -> sender.send(MESSAGE)).isInstanceOf(NotificationException.class);
		}

		// Past the end of the fault, which is also past the 30 second cooldown.
		clock.move(Duration.ofMinutes(1));
		sender.send(MESSAGE);

		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
		assertThat(provider.totalSent()).isEqualTo(1);
	}
}
