package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.RabbitOutboxPublisher;
import com.allocata.core.queue.RabbitTopologyConfig;

/**
 * Checks the RabbitMQ publisher on a throwaway RabbitMQ: the message arrives in the queue with
 * the payload as body, the event type as routing key and the ids as headers, and a send that
 * cannot be done throws, which is how the relay knows to keep the event PENDING. Only the
 * RabbitMQ setup is loaded, with no database. All data here is fake.
 */
@SpringBootTest(classes = { RabbitAutoConfiguration.class, RabbitTopologyConfig.class, RabbitOutboxPublisher.class },
		properties = "allocata.outbox.publisher=rabbit")
@Testcontainers
class RabbitOutboxPublisherTest {

	// The same family as docker-compose.yml, without the management page the test does not need.
	@Container
	static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4-alpine")
			.withExposedPorts(5672)
			.waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

	/** Points the app at the container, with the default login of a fresh RabbitMQ. */
	@DynamicPropertySource
	static void rabbitProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
		registry.add("spring.rabbitmq.username", () -> "guest");
		registry.add("spring.rabbitmq.password", () -> "guest");
	}

	@Autowired
	private RabbitOutboxPublisher publisher;

	@Autowired
	private RabbitTemplate rabbit;

	@Test
	void theMessageArrivesWithTheRightBodyKeyAndHeaders() {
		UUID eventId = UUID.randomUUID();
		UUID tenantId = UUID.randomUUID();
		String payload = "{\"hold_id\":\"fake\"}";
		OutboxEvent event = new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), payload);
		ReflectionTestUtils.setField(event, "id", eventId);

		publisher.publish(event);

		Message received = rabbit.receive(RabbitTopologyConfig.QUEUE, 5000);
		assertThat(received).isNotNull();
		assertThat(new String(received.getBody())).isEqualTo(payload);
		assertThat(received.getMessageProperties().getReceivedRoutingKey()).isEqualTo("hold.created");
		assertThat(received.getMessageProperties().getContentType()).isEqualTo("application/json");
		assertThat(received.getMessageProperties().getReceivedDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
		assertThat(received.getMessageProperties().getMessageId()).isEqualTo(eventId.toString());
		assertThat(received.getMessageProperties().<String>getHeader("event-id")).isEqualTo(eventId.toString());
		assertThat(received.getMessageProperties().<String>getHeader("event-type")).isEqualTo("HOLD_CREATED");
		assertThat(received.getMessageProperties().<String>getHeader("tenant-id")).isEqualTo(tenantId.toString());
	}

	@Test
	void theIdsSavedWithTheEventAreSentAsHeaders() {
		OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
				"{}");
		event.keepIds("fake-correlation-1", "0123456789abcdef0123456789abcdef");

		publisher.publish(event);

		Message received = rabbit.receive(RabbitTopologyConfig.QUEUE, 5000);
		assertThat(received).isNotNull();
		assertThat(received.getMessageProperties().<String>getHeader("correlation-id"))
				.isEqualTo("fake-correlation-1");
		assertThat(received.getMessageProperties().<String>getHeader("trace-id"))
				.isEqualTo("0123456789abcdef0123456789abcdef");
	}

	@Test
	void anEventWithoutIdsSendsNoIdHeaders() {
		OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
				"{}");

		publisher.publish(event);

		Message received = rabbit.receive(RabbitTopologyConfig.QUEUE, 5000);
		assertThat(received).isNotNull();
		assertThat(received.getMessageProperties().getHeaders()).doesNotContainKeys("correlation-id", "trace-id");
	}

	@Test
	void everyEventTypeGetsItsOwnRoutingKey() {
		OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.ORDER_CANCELLED, UUID.randomUUID(),
				"{}");

		publisher.publish(event);

		Message received = rabbit.receive(RabbitTopologyConfig.QUEUE, 5000);
		assertThat(received).isNotNull();
		assertThat(received.getMessageProperties().getReceivedRoutingKey()).isEqualTo("order.cancelled");
	}

	@Test
	void aSendThatCannotBeDoneThrows() {
		// Nothing listens on port 1, so the send fails at once, as it does when RabbitMQ is down.
		CachingConnectionFactory unreachable = new CachingConnectionFactory("localhost", 1);
		unreachable.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.SIMPLE);
		RabbitOutboxPublisher broken = new RabbitOutboxPublisher(new RabbitTemplate(unreachable),
				Duration.ofSeconds(1));
		OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
				"{}");

		assertThatThrownBy(() -> broken.publish(event)).isInstanceOf(AmqpException.class);

		unreachable.destroy();
	}
}
