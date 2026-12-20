package com.allocata.core.outbox;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sends the events waiting in the outbox. One call takes one batch: it claims the oldest PENDING
 * events (other relays skip them while this one holds them), gives each to the publisher and marks
 * it SENT. All of it is one transaction.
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

	public OutboxRelay(OutboxEventRepository events, OutboxPublisher publisher) {
		this.events = events;
		this.publisher = publisher;
	}

	/**
	 * Sends up to {@code batchSize} events and returns how many were sent. An event that fails is
	 * logged, gets one more attempt on its row and stays PENDING. It does not stop the others.
	 */
	@Transactional
	public int relayBatch(int batchSize) {
		List<OutboxEvent> batch = events.claimPending(batchSize);
		int sent = 0;
		for (OutboxEvent event : batch) {
			try {
				publisher.publish(event);
				event.markSent();
				sent++;
			}
			catch (RuntimeException e) {
				event.recordFailedAttempt();
				log.warn("Could not send outbox event {}, it stays PENDING", event.getId(), e);
			}
		}
		return sent;
	}
}
