package com.allocata.core.telemetry;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.ExchangeTypes;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import com.allocata.core.api.CorrelationIdFilter;
import com.allocata.core.outbox.RabbitOutboxPublisher;
import com.allocata.core.queue.RabbitTopologyConfig;

/**
 * Feeds the {@link TelemetryBus} from RabbitMQ. Each instance of the app has a temporary queue of its own on the
 * events exchange, so every instance gets a copy of every event, and the work queue of the consumer is not touched.
 * RabbitMQ deletes the queue when the app disconnects, so nothing piles up while the app is down.
 *
 * <p>Only the headers are read, never the body. A message without an event type or a usable tenant id is ignored,
 * because nobody could be chosen to receive it.
 */
@Component
public class TelemetryListener {

	private static final Logger log = LoggerFactory.getLogger(TelemetryListener.class);

	private final TelemetryBus bus;

	public TelemetryListener(TelemetryBus bus) {
		this.bus = bus;
	}

	/** An empty {@code @Queue} is a new queue with a random name, used by this app alone and deleted after it. */
	@RabbitListener(autoStartup = "${allocata.telemetry.listener-enabled:true}",
			bindings = @QueueBinding(value = @Queue,
					exchange = @Exchange(value = RabbitTopologyConfig.EXCHANGE, type = ExchangeTypes.TOPIC),
					key = RabbitTopologyConfig.ALL_EVENTS))
	public void receive(Message message) {
		String type = header(message, RabbitOutboxPublisher.EVENT_TYPE_HEADER);
		UUID tenantId = tenant(header(message, RabbitOutboxPublisher.TENANT_ID_HEADER));
		if (type == null || tenantId == null) {
			log.debug("Ignored a message that has no event type or tenant id");
			return;
		}
		// The caller of a request can choose the correlation id, and anyone who can write to the exchange can set
		// headers, so it is shown only if it is safe.
		String correlationId = header(message, RabbitOutboxPublisher.CORRELATION_ID_HEADER);
		bus.publish(tenantId, new TelemetryEvent(type, header(message, RabbitOutboxPublisher.EVENT_ID_HEADER),
				Instant.now(), CorrelationIdFilter.isSafeId(correlationId) ? correlationId : null));
	}

	private static String header(Message message, String name) {
		Object value = message.getMessageProperties().getHeader(name);
		return value == null ? null : value.toString();
	}

	private static UUID tenant(String id) {
		try {
			return id == null ? null : UUID.fromString(id);
		}
		catch (IllegalArgumentException e) {
			return null;
		}
	}
}
