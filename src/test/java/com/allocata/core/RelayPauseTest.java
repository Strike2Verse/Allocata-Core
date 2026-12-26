package com.allocata.core;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;
import com.allocata.core.outbox.OutboxRelay;
import com.allocata.core.outbox.OutboxRelayJob;

/**
 * Checks the paused relay fault without any container: while it is on the job does not touch the outbox, so the
 * events stay there, and afterwards it sends again.
 */
class RelayPauseTest {

	private final OutboxRelay relay = mock(OutboxRelay.class);
	private final FaultStore faults = new FaultStore(Duration.ofMinutes(5));
	private final OutboxRelayJob job = new OutboxRelayJob(relay, 100, faults);

	@Test
	void whileTheRelayIsPausedItLeavesTheOutboxAlone() {
		faults.start(FaultType.PAUSE_RELAY, Duration.ofMinutes(1));

		job.run();

		verifyNoInteractions(relay);
	}

	@Test
	void whenTheFaultEndsTheRelaySendsAgain() {
		faults.start(FaultType.PAUSE_RELAY, Duration.ofMinutes(1));
		job.run();
		faults.stop(FaultType.PAUSE_RELAY);

		job.run();

		verify(relay).relayBatch(100);
	}
}
