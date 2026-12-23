package com.allocata.core.queue;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Makes sure a consumer does the work for an event only once, even if the event arrives twice.
 * It writes a row in {@code processed_events} and does the work in the same transaction. If the
 * row is already there, the event was handled before and the work is skipped. If the work fails,
 * the transaction is rolled back, the row goes with it, and the next try does the work again.
 *
 * <p>Only what the work saves in this database is rolled back. Something it does elsewhere, such
 * as sending an email, cannot be taken back.
 */
@Component
public class EventDeduplicator {

	private final JdbcTemplate jdbc;

	public EventDeduplicator(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** Runs the work unless this consumer has handled the event. Returns true if the work was run. */
	@Transactional
	public boolean runOnce(String consumer, UUID eventId, Runnable work) {
		// If another copy of the same event is being handled right now, this waits until it is done.
		int inserted = jdbc.update(
				"INSERT INTO processed_events (consumer, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING", consumer,
				eventId);
		if (inserted == 0) {
			return false;
		}
		work.run();
		return true;
	}
}
