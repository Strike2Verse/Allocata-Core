package com.allocata.core.queue;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Chooses the handler the consumer uses: the real one, wrapped so that a repeated event is skipped.
 * To add real work later, replace {@link LoggingOutboxEventHandler} here.
 */
@Configuration
public class EventHandlingConfig {

	@Bean
	OutboxEventHandler outboxEventHandler(EventDeduplicator deduplicator) {
		return new DeduplicatingOutboxEventHandler(new LoggingOutboxEventHandler(), deduplicator);
	}
}
