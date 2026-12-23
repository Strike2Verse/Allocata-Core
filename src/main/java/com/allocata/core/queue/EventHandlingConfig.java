package com.allocata.core.queue;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.allocata.core.waitlist.WaitlistPromotionService;

import tools.jackson.databind.json.JsonMapper;

/**
 * Chooses the handler the consumer uses: the logging handler and the waitlist promotion, one after
 * the other, wrapped so that a repeated event is skipped. The wrapper runs both in one
 * transaction, so a promotion and the note that the event was handled are saved together or not
 * at all. To add more work, add a handler to the list.
 */
@Configuration
public class EventHandlingConfig {

	@Bean
	OutboxEventHandler outboxEventHandler(EventDeduplicator deduplicator, WaitlistPromotionService promotion,
			JsonMapper json) {
		OutboxEventHandler all = new RoutingOutboxEventHandler(
				List.of(new LoggingOutboxEventHandler(), new WaitlistPromotionHandler(promotion, json)));
		return new DeduplicatingOutboxEventHandler(all, deduplicator);
	}
}
