package com.allocata.core.outbox;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.allocata.core.queue.RabbitTopologyConfig;

/**
 * Sends an outbox event to RabbitMQ and waits until RabbitMQ confirms that it saved the message.
 * If there is no confirm in time, or RabbitMQ cannot be reached, it throws, and the relay leaves
 * the event PENDING to be tried again.
 *
 * <p>The message body is the payload of the event. The routing key is the event type in lower
 * case with a dot, so {@code HOLD_CREATED} becomes {@code hold.created}. The ids go in headers,
 * so a consumer can see what an event is about without opening the body.
 *
 * <p>The correlation id and trace id saved with the event go in headers too, when it has them. They
 * are the ids of the request or run that wrote the event, not of the relay run that sends it.
 *
 * <p>Used unless {@code allocata.outbox.publisher} is set to {@code logging}.
 */
@Component
@ConditionalOnProperty(name = "allocata.outbox.publisher", havingValue = "rabbit", matchIfMissing = true)
public class RabbitOutboxPublisher implements OutboxPublisher {

	public static final String EVENT_ID_HEADER = "event-id";
	public static final String EVENT_TYPE_HEADER = "event-type";
	public static final String TENANT_ID_HEADER = "tenant-id";
	public static final String CORRELATION_ID_HEADER = "correlation-id";
	public static final String TRACE_ID_HEADER = "trace-id";

	private final RabbitTemplate rabbit;
	private final Duration confirmTimeout;

	public RabbitOutboxPublisher(RabbitTemplate rabbit,
			@Value("${allocata.outbox.confirm-timeout:5s}") Duration confirmTimeout) {
		this.rabbit = rabbit;
		this.confirmTimeout = confirmTimeout;
	}

	@Override
	public void publish(OutboxEvent event) {
		Message message = toMessage(event);
		String routingKey = routingKey(event.getEventType());
		// Sending and waiting for the confirm happen on the same channel, inside invoke.
		rabbit.invoke(operations -> {
			operations.send(RabbitTopologyConfig.EXCHANGE, routingKey, message);
			operations.waitForConfirmsOrDie(confirmTimeout.toMillis());
			return null;
		});
	}

	/** {@code HOLD_CREATED} becomes {@code hold.created}. */
	static String routingKey(String eventType) {
		return eventType.toLowerCase().replace('_', '.');
	}

	private static Message toMessage(OutboxEvent event) {
		MessageProperties properties = new MessageProperties();
		properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
		properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
		properties.setHeader(EVENT_TYPE_HEADER, event.getEventType());
		properties.setHeader(TENANT_ID_HEADER, event.getTenantId().toString());
		if (event.getId() != null) {
			properties.setMessageId(event.getId().toString());
			properties.setHeader(EVENT_ID_HEADER, event.getId().toString());
		}
		// An event written outside a request or run has no ids, and then there is no header at all.
		if (event.getCorrelationId() != null) {
			properties.setHeader(CORRELATION_ID_HEADER, event.getCorrelationId());
		}
		if (event.getTraceId() != null) {
			properties.setHeader(TRACE_ID_HEADER, event.getTraceId());
		}
		return MessageBuilder.withBody(event.getPayload().getBytes(StandardCharsets.UTF_8))
				.andProperties(properties)
				.build();
	}
}
