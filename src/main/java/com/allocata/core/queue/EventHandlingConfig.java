package com.allocata.core.queue;

import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.allocata.core.chaos.FaultStore;
import com.allocata.core.notification.NotificationSender;
import com.allocata.core.user.UserRepository;
import com.allocata.core.waitlist.WaitlistPromotionService;

import tools.jackson.databind.json.JsonMapper;

/**
 * Chooses the handler the consumer uses: the logging handler, the waitlist promotion and the
 * notification, one after the other, wrapped so that a repeated event is skipped. The wrapper runs
 * them in one transaction, so a promotion and the note that the event was handled are saved
 * together or not at all. To add more work, add a handler to the list. Around all of it is the slow consumer fault,
 * which only waits while an admin has switched it on.
 */
@Configuration
public class EventHandlingConfig {

	@Bean
	OutboxEventHandler outboxEventHandler(EventDeduplicator deduplicator, WaitlistPromotionService promotion,
			UserRepository users, NotificationSender notifications, JsonMapper json, FaultStore faults,
			@Value("${allocata.chaos.slow-consumer-delay:2s}") Duration slowDelay) {
		OutboxEventHandler all = new RoutingOutboxEventHandler(List.of(new LoggingOutboxEventHandler(),
				new WaitlistPromotionHandler(promotion, json), new NotificationHandler(users, notifications, json)));
		return new SlowConsumerHandler(new DeduplicatingOutboxEventHandler(all, deduplicator), faults, slowDelay);
	}
}
