package com.allocata.core.queue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.nio.charset.StandardCharsets;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import com.allocata.core.logging.LogContext;
import com.allocata.core.outbox.RabbitOutboxPublisher;

/**
 * Reads the events that the relay sent to RabbitMQ, logs the event type and the ids (never the
 * body) and gives the event to the {@link OutboxEventHandler}, which does the work.
 *
 * <p>If the handler fails, the message is tried again, waiting longer each time (see the retry
 * settings in application.yml). A message without an event type is rejected at once and is not
 * tried again, because it would fail the same way every time.
 *
 * <p>An event can arrive more than once, because the relay sends at least once. Real handlers
 * will have to cope with that.
 *
 * <p>While a message is handled, the correlation id and trace id from its headers are in the logging
 * context, so these log lines can be found together with those of the request that caused the event.
 */
@Component
public class OutboxEventConsumer {

	private static final Logger log = LoggerFactory.getLogger(OutboxEventConsumer.class);

	private final OutboxEventHandler handler;

	public OutboxEventConsumer(OutboxEventHandler handler) {
		this.handler = handler;
	}

	/** The name of the listener, so that it can be found and stopped. */
	public static final String LISTENER_ID = "outbox-events";

	/** Can be turned off with {@code allocata.queue.consumer-enabled}, which the tests do. */
	@RabbitListener(id = LISTENER_ID, queues = RabbitTopologyConfig.QUEUE,
			autoStartup = "${allocata.queue.consumer-enabled:true}")
	public void consume(Message message) {
		// The ids are taken out again when the block ends, also when the handler throws.
		try (LogContext.Restored ignored = LogContext.restore(
				header(message, RabbitOutboxPublisher.CORRELATION_ID_HEADER),
				header(message, RabbitOutboxPublisher.TRACE_ID_HEADER))) {
			handle(message);
		}
	}

	private void handle(Message message) {
		Object type = message.getMessageProperties().getHeader(RabbitOutboxPublisher.EVENT_TYPE_HEADER);
		if (type == null) {
			log.warn("Rejected a message with no event type (routing key {})",
					message.getMessageProperties().getReceivedRoutingKey());
			throw new AmqpRejectAndDontRequeueException("The message has no event type");
		}
		String eventId = header(message, RabbitOutboxPublisher.EVENT_ID_HEADER);
		String tenantId = header(message, RabbitOutboxPublisher.TENANT_ID_HEADER);
		log.info("Received event {} id={} tenant={}", type, eventId, tenantId);
		handler.handle(new ReceivedEvent(type.toString(), eventId, tenantId,
				new String(message.getBody(), StandardCharsets.UTF_8)));
	}

	private static String header(Message message, String name) {
		Object value = message.getMessageProperties().getHeader(name);
		return value == null ? null : value.toString();
	}
}
