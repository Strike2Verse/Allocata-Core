package com.allocata.core.queue;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.boot.amqp.autoconfigure.RabbitListenerRetrySettingsCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The waits and the number of tries come from the settings in application.yml. This adds two
 * rules to them:
 * <ul>
 * <li>a message that the consumer rejected on purpose is not tried again, because it would be
 * rejected the same way every time;
 * <li>a message that still fails on the last try is rejected and not put back, so RabbitMQ moves
 * it to the dead-letter queue. Without this, Spring would drop it.
 * </ul>
 */
@Configuration
public class ConsumerRetryConfig {

	@Bean
	RabbitListenerRetrySettingsCustomizer doNotRetryRejectedMessages() {
		return settings -> settings.setExceptionPredicate(error -> !wasRejectedOnPurpose(error));
	}

	@Bean
	MessageRecoverer sendPoisonMessagesToTheDeadLetterQueue() {
		return new RejectAndDontRequeueRecoverer();
	}

	/** The listener wraps what it throws, so the whole chain of causes is looked at. */
	static boolean wasRejectedOnPurpose(Throwable error) {
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (cause instanceof AmqpRejectAndDontRequeueException) {
				return true;
			}
		}
		return false;
	}
}
