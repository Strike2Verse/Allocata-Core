package com.allocata.core.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;
import com.allocata.core.logging.LogContext;

/**
 * Every few seconds, sends the events waiting in the outbox. A run keeps taking batches until a
 * batch comes back not full, so a long queue is emptied in one run.
 *
 * <p>While the {@code PAUSE_RELAY} fault is on, nothing is sent and the events stay in the outbox, not yet tried.
 */
@Component
public class OutboxRelayJob {

	private static final Logger log = LoggerFactory.getLogger(OutboxRelayJob.class);

	private final OutboxRelay relay;
	private final int batchSize;

	private final FaultStore faults;

	public OutboxRelayJob(OutboxRelay relay, @Value("${allocata.outbox.batch-size:100}") int batchSize,
			FaultStore faults) {
		this.relay = relay;
		this.faults = faults;
		this.batchSize = batchSize;
	}

	/** The wait is counted from the end of one run to the start of the next, so runs never overlap. */
	@Scheduled(fixedDelayString = "${allocata.outbox.relay-delay:5s}",
			initialDelayString = "${allocata.outbox.relay-delay:5s}")
	public void run() {
		if (paused()) {
			return;
		}
		// Every log line of this run shows the same run id.
		try (LogContext.Run ignored = LogContext.startRun("outbox-relay")) {
			try {
				int sent;
				do {
					sent = relay.relayBatch(batchSize);
				}
				while (sent == batchSize && !paused());
			}
			catch (RuntimeException e) {
				log.warn("The outbox relay run failed, it will try again", e);
			}
		}
	}

	private boolean paused() {
		return faults.isOn(FaultType.PAUSE_RELAY);
	}
}
