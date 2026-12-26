package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;

/** Checks the fault store on its own, with a clock the test moves, so nothing has to wait. */
class FaultStoreTest {

	/** A clock that stands still until the test moves it. */
	private static final class MovableClock extends Clock {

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

	private final MovableClock clock = new MovableClock();
	private final FaultStore faults = new FaultStore(Duration.ofMinutes(5), clock);

	@Test
	void aFaultEndsByItself() {
		faults.start(FaultType.PAUSE_RELAY, Duration.ofSeconds(30));

		clock.move(Duration.ofSeconds(29));
		assertThat(faults.isOn(FaultType.PAUSE_RELAY)).isTrue();
		assertThat(faults.isOn(FaultType.PAUSE_CONSUMER)).isFalse();

		clock.move(Duration.ofSeconds(1));
		assertThat(faults.isOn(FaultType.PAUSE_RELAY)).isFalse();
		assertThat(faults.active()).isEmpty();
	}

	@Test
	void aFaultCanBeSwitchedOffEarly() {
		faults.start(FaultType.SLOW_CONSUMER, Duration.ofSeconds(30));

		faults.stop(FaultType.SLOW_CONSUMER);

		assertThat(faults.isOn(FaultType.SLOW_CONSUMER)).isFalse();
	}

	@Test
	void aTimeThatIsZeroOrTooLongIsRefused() {
		assertThatThrownBy(() -> faults.start(FaultType.PAUSE_RELAY, Duration.ZERO))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> faults.start(FaultType.PAUSE_RELAY, Duration.ofSeconds(301)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThat(faults.active()).isEmpty();
	}
}
