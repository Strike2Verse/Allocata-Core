package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.allocata.core.breaker.BreakerProperties;
import com.allocata.core.breaker.BreakerState;
import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitBreakerFactory;
import com.allocata.core.breaker.CircuitOpenException;
import com.allocata.core.notification.FakeNotificationProvider;
import com.allocata.core.notification.Notification;
import com.allocata.core.notification.NotificationException;
import com.allocata.core.notification.NotificationProvider;
import com.allocata.core.notification.NotificationSender;

/**
 * The sender behind its circuit breaker, with the default settings (20 calls, more than 50
 * percent, a 30 second cooldown). A clock the test moves by hand replaces waiting. No database or
 * Spring is needed.
 */
class NotificationSenderTest {

	private final MovableClock clock = new MovableClock();
	private final CircuitBreakerFactory breakers = new CircuitBreakerFactory(new BreakerProperties(), clock);
	private final CircuitBreaker breaker = breakers.named(NotificationSender.BREAKER_NAME);
	private final Notification message = new Notification("buyer1@example.com", "A seat is held for you", "Check out soon.");

	@Test
	void theProviderIsCalledWhileItWorks() {
		FakeNotificationProvider provider = new FakeNotificationProvider();
		NotificationSender sender = new NotificationSender(provider, breakers);

		sender.send(message);

		assertThat(provider.sentMessages()).containsExactly(message);
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
	}

	@Test
	void aFailedSendReachesTheCallerAndIsCounted() {
		FakeNotificationProvider provider = new FakeNotificationProvider();
		provider.setDown(true);
		NotificationSender sender = new NotificationSender(provider, breakers);

		assertThatThrownBy(() -> sender.send(message)).isInstanceOf(NotificationException.class);

		assertThat(breaker.recentFailures()).isEqualTo(1);
	}

	@Test
	void afterTwentyFailedSendsTheBreakerOpensAndTheProviderIsNotCalledAgain() {
		AtomicInteger providerCalls = new AtomicInteger();
		NotificationProvider alwaysDown = notification -> {
			providerCalls.incrementAndGet();
			throw new NotificationException("The notification provider is down");
		};
		NotificationSender sender = new NotificationSender(alwaysDown, breakers);

		for (int i = 0; i < 20; i++) {
			assertThatThrownBy(() -> sender.send(message)).isInstanceOf(NotificationException.class);
		}
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
		assertThat(providerCalls).hasValue(20);

		// Now the sends fail at once with a different error, and the provider is left alone.
		for (int i = 0; i < 5; i++) {
			assertThatThrownBy(() -> sender.send(message)).isInstanceOf(CircuitOpenException.class);
		}
		assertThat(providerCalls).hasValue(20);
	}

	@Test
	void whenTheProviderIsBackASendAfterTheCooldownClosesTheBreaker() {
		FakeNotificationProvider provider = new FakeNotificationProvider();
		provider.setDown(true);
		NotificationSender sender = new NotificationSender(provider, breakers);
		for (int i = 0; i < 20; i++) {
			assertThatThrownBy(() -> sender.send(message)).isInstanceOf(NotificationException.class);
		}
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);

		provider.setDown(false);
		// Still inside the cooldown, so the working provider is not even tried.
		clock.advance(Duration.ofSeconds(29));
		assertThatThrownBy(() -> sender.send(message)).isInstanceOf(CircuitOpenException.class);
		assertThat(provider.sentMessages()).isEmpty();

		// The cooldown is over. This send is the test call, and it works.
		clock.advance(Duration.ofSeconds(1));
		sender.send(message);

		assertThat(provider.sentMessages()).containsExactly(message);
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
	}
}
