package com.allocata.core.outbox;

import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sends the events waiting in the outbox. One call takes one batch: it claims the oldest PENDING
 * events that are due (other relays skip them while this one holds them), gives each to the
 * publisher and marks it SENT. All of it is one transaction.
 *
 * <p>An event that fails waits longer before each new try, and is marked FAILED when it has failed
 * too often (see {@link OutboxRetryPolicy}). The others in the batch are not held up.
 *
 * <p>If the app stops in the middle, the transaction is rolled back and the events stay PENDING, so
 * none is lost. The price is that an event may be sent twice, if the publisher got it just before
 * the stop. Whoever receives events must cope with that.
 */
@Service
public class OutboxRelay {

	private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

	private final OutboxEventRepository events;
	private final OutboxPublisher publisher;
	private final OutboxRetryPolicy retryPolicy;

	public OutboxRelay(OutboxEventRepository events, OutboxPublisher publisher, OutboxRetryPolicy retryPolicy) {
		this.events = events;
		this.publisher = publisher;
		this.retryPolicy = retryPolicy;
	}

	/** Sends up to {@code batchSize} events that are due now, and returns how many were sent. */
	@Transactional
	public int relayBatch(int batchSize) {
		return relayBatch(batchSize, Instant.now());
	}

	/**
	 * Sends up to {@code batchSize} events that are due at {@code now}, and returns how many were
	 * sent. An event that fails is logged and gets one more attempt on its row. Unless it has used
	 * up its attempts, it stays PENDING and waits for its next time. It does not stop the others.
	 */
	@Transactional
	public int relayBatch(int batchSize, Instant now) {
		List<OutboxEvent> batch = events.claimPending(batchSize, now);
		int sent = 0;
		for (OutboxEvent event : batch) {
			try {
				publisher.publish(event);
				event.markSent();
				sent++;
			}
			catch (RuntimeException e) {
				recordFailure(event, now, e);
			}
		}
		return sent;
	}

	private void recordFailure(OutboxEvent event, Instant now, RuntimeException error) {
		event.recordFailedAttempt(now.plus(retryPolicy.delayAfter(event.getAttempts() + 1)));
		if (retryPolicy.isExhausted(event.getAttempts())) {
			event.markFailed();
			log.error("Giving up on outbox event {} after {} attempts", event.getId(), event.getAttempts(), error);
		}
		else {
			log.warn("Could not send outbox event {}, attempt {}, it will be tried again at {}", event.getId(),
					event.getAttempts(), event.getNextAttemptAt(), error);
		}
	}
}
