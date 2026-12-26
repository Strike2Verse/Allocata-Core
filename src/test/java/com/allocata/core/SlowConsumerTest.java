package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;
import com.allocata.core.notification.NotificationSender;
import com.allocata.core.queue.EventDeduplicator;
import com.allocata.core.queue.EventHandlingConfig;
import com.allocata.core.queue.ReceivedEvent;
import com.allocata.core.queue.SlowConsumerHandler;
import com.allocata.core.user.UserRepository;
import com.allocata.core.waitlist.WaitlistPromotionService;

import tools.jackson.databind.json.JsonMapper;

/**
 * Checks the slow consumer fault with a clock the test moves and a wait that is only written down, so nothing really
 * sleeps and no container is needed. All data here is fake.
 */
class SlowConsumerTest {

	private static final Duration DELAY = Duration.ofSeconds(2);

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

	private final MovableClock clock = new MovableClock();
	private final FaultStore faults = new FaultStore(Duration.ofMinutes(5), clock);
	/** What happened, in order. */
	private final List<String> steps = new ArrayList<>();
	private final SlowConsumerHandler handler = new SlowConsumerHandler(
			event -> steps.add("handled " + event.eventId()), faults, DELAY, time -> steps.add("waited " + time));

	@Test
	void withTheFaultOnTheEventIsHandledAfterTheWait() {
		faults.start(FaultType.SLOW_CONSUMER, Duration.ofMinutes(1));

		handler.handle(event("fake-1"));

		assertThat(steps).containsExactly("waited PT2S", "handled fake-1");
	}

	@Test
	void afterTheFaultEndsThereIsNoWait() {
		faults.start(FaultType.SLOW_CONSUMER, Duration.ofMinutes(1));
		clock.move(Duration.ofMinutes(1));

		handler.handle(event("fake-2"));

		assertThat(steps).containsExactly("handled fake-2");
	}

	@Test
	void anotherFaultDoesNotSlowTheConsumer() {
		faults.start(FaultType.PAUSE_RELAY, Duration.ofMinutes(1));

		handler.handle(event("fake-3"));

		assertThat(steps).containsExactly("handled fake-3");
	}

	@Test
	void theAppPutsTheSlowConsumerAroundItsHandlers() {
		Object built = ReflectionTestUtils.invokeMethod(new EventHandlingConfig(), "outboxEventHandler",
				mock(EventDeduplicator.class), mock(WaitlistPromotionService.class), mock(UserRepository.class),
				mock(NotificationSender.class), mock(JsonMapper.class), faults, DELAY);

		assertThat(built).isInstanceOf(SlowConsumerHandler.class);
	}

	private static ReceivedEvent event(String id) {
		return new ReceivedEvent("HOLD_CREATED", id, "fake-tenant", "{}");
	}
}
