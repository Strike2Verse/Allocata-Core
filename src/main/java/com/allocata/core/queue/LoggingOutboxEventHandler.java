package com.allocata.core.queue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes a log line with the event type and the ids, never the payload. It does nothing else yet.
 * {@link EventHandlingConfig} makes it the handler of the consumer.
 */
public class LoggingOutboxEventHandler implements OutboxEventHandler {

	private static final Logger log = LoggerFactory.getLogger(LoggingOutboxEventHandler.class);

	@Override
	public void handle(ReceivedEvent event) {
		log.info("Handled event {} id={} tenant={}", event.type(), event.eventId(), event.tenantId());
	}
}
