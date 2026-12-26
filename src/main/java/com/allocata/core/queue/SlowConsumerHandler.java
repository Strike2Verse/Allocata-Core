package com.allocata.core.queue;

import java.time.Duration;
import java.util.function.Consumer;

import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;

/**
 * Imitates a slow consumer: while the {@code SLOW_CONSUMER} fault is on, it waits before it gives an event to the
 * real handler. The event is not changed and not dropped, it is only handled later.
 *
 * <p>It goes around the other handlers, so the wait happens before any database transaction starts and no database
 * connection is held while waiting.
 */
public class SlowConsumerHandler implements OutboxEventHandler {

	private final OutboxEventHandler next;
	private final FaultStore faults;
	private final Duration delay;
	private final Consumer<Duration> pause;

	public SlowConsumerHandler(OutboxEventHandler next, FaultStore faults, Duration delay) {
		this(next, faults, delay, SlowConsumerHandler::sleep);
	}

	/** With a way to wait of its own, so a test can see the wait instead of sitting through it. */
	public SlowConsumerHandler(OutboxEventHandler next, FaultStore faults, Duration delay, Consumer<Duration> pause) {
		if (!delay.isPositive()) {
			throw new IllegalStateException("allocata.chaos.slow-consumer-delay must be more than 0");
		}
		this.next = next;
		this.faults = faults;
		this.delay = delay;
		this.pause = pause;
	}

	@Override
	public void handle(ReceivedEvent event) {
		if (faults.isOn(FaultType.SLOW_CONSUMER)) {
			pause.accept(delay);
		}
		next.handle(event);
	}

	private static void sleep(Duration time) {
		try {
			Thread.sleep(time);
		}
		catch (InterruptedException e) {
			// The app is stopping. Keep the mark and handle the event now, so that it is not lost.
			Thread.currentThread().interrupt();
		}
	}
}
