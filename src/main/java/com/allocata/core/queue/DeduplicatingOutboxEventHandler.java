package com.allocata.core.queue;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wraps another handler so that an event it has already handled is skipped. An event without a
 * usable id cannot be recognised again, so it is handed on every time.
 */
public class DeduplicatingOutboxEventHandler implements OutboxEventHandler {

	private static final Logger log = LoggerFactory.getLogger(DeduplicatingOutboxEventHandler.class);

	private final OutboxEventHandler delegate;
	private final EventDeduplicator deduplicator;

	public DeduplicatingOutboxEventHandler(OutboxEventHandler delegate, EventDeduplicator deduplicator) {
		this.delegate = delegate;
		this.deduplicator = deduplicator;
	}

	@Override
	public void handle(ReceivedEvent event) {
		UUID eventId = parse(event.eventId());
		if (eventId == null) {
			delegate.handle(event);
			return;
		}
		if (!deduplicator.runOnce(delegate.name(), eventId, () -> delegate.handle(event))) {
			log.info("Skipped event {} id={}, it was already handled", event.type(), event.eventId());
		}
	}

	@Override
	public String name() {
		return delegate.name();
	}

	private static UUID parse(String id) {
		try {
			return id == null ? null : UUID.fromString(id);
		}
		catch (IllegalArgumentException e) {
			return null;
		}
	}
}
