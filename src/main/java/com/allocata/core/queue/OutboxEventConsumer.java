package com.allocata.core.queue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import com.allocata.core.outbox.RabbitOutboxPublisher;

/**
 * Reads the events that the relay sent to RabbitMQ. For now it only logs the event type and the
 * ids, never the body. Later consumers (an email, the waitlist) will do real work here.
 *
 * <p>A message without an event type is rejected and is not put back in the queue, because it
 * would fail the same way every time. Retries and a dead-letter queue come later.
 *
 * <p>An event can arrive more than once, because the relay sends at least once. Real consumers
 * will have to cope with that.
 */
@Component
public class OutboxEventConsumer {

	private static final Logger log = LoggerFactory.getLogger(OutboxEventConsumer.class);

	/** Can be turned off with {@code allocata.queue.consumer-enabled}, which the tests do. */
	@RabbitListener(queues = RabbitTopologyConfig.QUEUE, autoStartup = "${allocata.queue.consumer-enabled:true}")
	public void consume(Message message) {
		Object type = message.getMessageProperties().getHeader(RabbitOutboxPublisher.EVENT_TYPE_HEADER);
		if (type == null) {
			log.warn("Rejected a message with no event type (routing key {})",
					message.getMessageProperties().getReceivedRoutingKey());
			throw new AmqpRejectAndDontRequeueException("The message has no event type");
		}
		log.info("Received event {} id={} tenant={}", type,
				message.getMessageProperties().getHeader(RabbitOutboxPublisher.EVENT_ID_HEADER),
				message.getMessageProperties().getHeader(RabbitOutboxPublisher.TENANT_ID_HEADER));
	}
}
