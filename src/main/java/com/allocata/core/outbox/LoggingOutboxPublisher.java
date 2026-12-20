package com.allocata.core.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Writes a log line for each event instead of sending it anywhere. It logs the type and the ids
 * only, never the payload. It stands in until the RabbitMQ publisher exists.
 */
@Component
public class LoggingOutboxPublisher implements OutboxPublisher {

	private static final Logger log = LoggerFactory.getLogger(LoggingOutboxPublisher.class);

	@Override
	public void publish(OutboxEvent event) {
		log.info("Outbox event {} id={} aggregate={} tenant={}", event.getEventType(), event.getId(),
				event.getAggregateId(), event.getTenantId());
	}
}
