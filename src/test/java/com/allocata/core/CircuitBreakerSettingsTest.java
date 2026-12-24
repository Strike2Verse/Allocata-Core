package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.allocata.core.breaker.BreakerProperties;
import com.allocata.core.breaker.BreakerState;
import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitBreakerFactory;
import com.allocata.core.breaker.CircuitOpenException;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The settings in {@code allocata.breaker.*}, the factory that makes named breakers from them, and
 * the log line written at every change of state. No database or Spring context is needed.
 */
class CircuitBreakerSettingsTest {

	private static final Duration COOLDOWN = Duration.ofSeconds(30);

	private final MovableClock clock = new MovableClock();
	private final Logger breakerLog = (Logger) LoggerFactory.getLogger(CircuitBreaker.class);
	private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

	@BeforeEach
	void listenToTheBreakerLog() {
		logs.start();
		breakerLog.addAppender(logs);
	}

	@AfterEach
	void stopListening() {
		breakerLog.detachAppender(logs);
	}

	@Test
	void withoutSettingsTheBreakerRemembersTwentyCallsAndOpensAboveFiftyPercentForThirtySeconds() {
		BreakerProperties settings = new BreakerProperties();

		assertThat(settings.getWindowSize()).isEqualTo(20);
		assertThat(settings.getFailureRatePercent()).isEqualTo(50);
		assertThat(settings.getCooldown()).isEqualTo(Duration.ofSeconds(30));
	}

	@Test
	void theSettingNamesInTheConfigurationAreRead() {
		Map<String, String> yaml = Map.of(
				"allocata.breaker.window-size", "4",
				"allocata.breaker.failure-rate-percent", "25",
				"allocata.breaker.cooldown", "10s");

		BreakerProperties settings = new Binder(new MapConfigurationPropertySource(yaml))
				.bind("allocata.breaker", BreakerProperties.class).get();

		assertThat(settings.getWindowSize()).isEqualTo(4);
		assertThat(settings.getFailureRatePercent()).isEqualTo(25);
		assertThat(settings.getCooldown()).isEqualTo(Duration.ofSeconds(10));
	}

	@Test
	void aBreakerFromTheFactoryFollowsTheSettings() {
		BreakerProperties settings = settings(4, 25, Duration.ofSeconds(10));
		CircuitBreaker breaker = new CircuitBreakerFactory(settings, clock).named("notification");

		// 1 failure of 4 is exactly 25 percent, which is not more than 25.
		fail(breaker);
		ok(breaker);
		ok(breaker);
		ok(breaker);
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
		fail(breaker);
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);

		// 2 failures of 4 is 50 percent, which opens it.
		fail(breaker);
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);

		// The cooldown is 10 seconds here, not the default 30.
		clock.advance(Duration.ofSeconds(9));
		assertThatThrownBy(() -> breaker.call(() -> "sent")).isInstanceOf(CircuitOpenException.class);
		clock.advance(Duration.ofSeconds(1));
		assertThat(breaker.call(() -> "sent")).isEqualTo("sent");
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
	}

	@Test
	void theSameNameGivesTheSameBreakerAndANewNameGivesANewOne() {
		CircuitBreakerFactory factory = new CircuitBreakerFactory(new BreakerProperties(), clock);

		CircuitBreaker notification = factory.named("notification");

		assertThat(factory.named("notification")).isSameAs(notification);
		assertThat(factory.named("payment")).isNotSameAs(notification);
		assertThat(notification.name()).isEqualTo("notification");
	}

	@Test
	void settingsThatMakeNoSenseAreRefused() {
		assertThatThrownBy(() -> settings(0, 50, COOLDOWN).check()).hasMessageContaining("at least one call");
		assertThatThrownBy(() -> settings(20, 0, COOLDOWN).check()).hasMessageContaining("1 to 99");
		assertThatThrownBy(() -> settings(20, 100, COOLDOWN).check()).hasMessageContaining("1 to 99");
		assertThatThrownBy(() -> settings(20, 50, Duration.ZERO).check()).hasMessageContaining("cooldown");
	}

	@Test
	void everyChangeOfStateIsLoggedWithTheNameAndTheCountsButNeverTheData() {
		CircuitBreaker breaker = new CircuitBreaker("notification", 4, 50, COOLDOWN, clock);

		// Calls that go through are not logged. The 4th failure opens the breaker.
		failWithPrivateDetail(breaker);
		failWithPrivateDetail(breaker);
		failWithPrivateDetail(breaker);
		assertThat(messages()).isEmpty();
		failWithPrivateDetail(breaker);
		assertThat(messages()).hasSize(1);
		assertThat(messages().get(0)).contains("notification", "opened", "4 of the last 4");

		// A refused call is not a change of state, so it is not logged. It would flood the log.
		assertThatThrownBy(() -> breaker.call(() -> "sent")).isInstanceOf(CircuitOpenException.class);
		assertThat(messages()).hasSize(1);

		// The cooldown ends and the canary fails: half open, then open again.
		clock.advance(COOLDOWN);
		failWithPrivateDetail(breaker);
		assertThat(messages()).hasSize(3);
		assertThat(messages().get(1)).contains("notification", "half open");
		assertThat(messages().get(2)).contains("notification", "opened again");

		// The next canary works: half open, then closed.
		clock.advance(COOLDOWN);
		ok(breaker);
		assertThat(messages()).hasSize(5);
		assertThat(messages().get(3)).contains("notification", "half open");
		assertThat(messages().get(4)).contains("notification", "closed");

		assertThat(messages()).noneMatch(line -> line.contains("private-detail-123"));
	}

	private List<String> messages() {
		return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
	}

	private static BreakerProperties settings(int windowSize, int failureRatePercent, Duration cooldown) {
		BreakerProperties settings = new BreakerProperties();
		settings.setWindowSize(windowSize);
		settings.setFailureRatePercent(failureRatePercent);
		settings.setCooldown(cooldown);
		return settings;
	}

	private static void ok(CircuitBreaker breaker) {
		breaker.call(() -> "sent");
	}

	private static void fail(CircuitBreaker breaker) {
		assertThatThrownBy(() -> breaker.call(() -> {
			throw new IllegalStateException("the provider is down");
		})).isInstanceOf(IllegalStateException.class);
	}

	/** A failure whose message holds something that must never reach the log. */
	private static void failWithPrivateDetail(CircuitBreaker breaker) {
		assertThatThrownBy(() -> breaker.call(() -> {
			throw new IllegalStateException("private-detail-123");
		})).isInstanceOf(IllegalStateException.class);
	}
}
