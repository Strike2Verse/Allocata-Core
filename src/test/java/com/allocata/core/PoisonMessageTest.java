package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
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
import com.allocata.core.queue.ConsumerRetryConfig;
import com.allocata.core.queue.OutboxEventConsumer;
import com.allocata.core.queue.OutboxEventHandler;
import com.allocata.core.queue.RabbitTopologyConfig;
import com.allocata.core.queue.ReceivedEvent;

/**
 * Checks on a throwaway RabbitMQ that a message that can never be handled ends up in the
 * dead-letter queue, with its body and headers, and does not come back to the events queue: both a
 * message whose handler keeps failing, after the last try, and a message with no event type, at
 * once. The waits are short here so the test is quick. Only the RabbitMQ setup is loaded, with no
 * database. All data here is fake.
 */
@SpringBootTest(classes = { RabbitAutoConfiguration.class, RabbitTopologyConfig.class, RabbitOutboxPublisher.class,
		OutboxEventConsumer.class, ConsumerRetryConfig.class, PoisonMessageTest.HandlerConfig.class },
		properties = { "allocata.outbox.publisher=rabbit", "allocata.queue.consumer-enabled=true",
				// 5 tries in all (the first and 4 retries), waiting 100, 200, 400 and 800 ms.
				"spring.rabbitmq.listener.simple.retry.enabled=true",
				"spring.rabbitmq.listener.simple.retry.max-retries=4",
				"spring.rabbitmq.listener.simple.retry.initial-interval=100ms",
				"spring.rabbitmq.listener.simple.retry.multiplier=2",
				"spring.rabbitmq.listener.simple.retry.max-interval=1s" })
@Testcontainers
class PoisonMessageTest {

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

	/** Counts its calls, and always throws. */
	static class AlwaysFailingHandler implements OutboxEventHandler {

		final AtomicInteger calls = new AtomicInteger();

		@Override
		public void handle(ReceivedEvent event) {
			calls.incrementAndGet();
			throw new IllegalStateException("this message can never be handled");
		}
	}

	@TestConfiguration
	static class HandlerConfig {
		@Bean
		AlwaysFailingHandler alwaysFailingHandler() {
			return new AlwaysFailingHandler();
		}
	}

	@Autowired
	private AlwaysFailingHandler handler;

	@Autowired
	private RabbitOutboxPublisher publisher;

	@Autowired
	private RabbitTemplate rabbit;

	@Autowired
	private AmqpAdmin admin;

	@BeforeEach
	void reset() {
		handler.calls.set(0);
		admin.purgeQueue(RabbitTopologyConfig.QUEUE);
		admin.purgeQueue(RabbitTopologyConfig.DEAD_LETTER_QUEUE);
	}

	@Test
	void aMessageThatKeepsFailingEndsUpInTheDeadLetterQueueAfterTheLastTry() {
		UUID eventId = UUID.randomUUID();
		String payload = "{\"note\":\"fake-payload-text\"}";
		OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
				payload);
		ReflectionTestUtils.setField(event, "id", eventId);

		publisher.publish(event);

		Message dead = rabbit.receive(RabbitTopologyConfig.DEAD_LETTER_QUEUE, 15000);
		assertThat(dead).isNotNull();
		// It was tried 5 times first, and the body and the headers are as they were sent.
		assertThat(handler.calls.get()).isEqualTo(5);
		assertThat(new String(dead.getBody(), StandardCharsets.UTF_8)).isEqualTo(payload);
		assertThat(dead.getMessageProperties().<String>getHeader("event-id")).isEqualTo(eventId.toString());
		assertThat(dead.getMessageProperties().<String>getHeader("event-type")).isEqualTo("HOLD_CREATED");
		assertThat(dead.getMessageProperties().getReceivedRoutingKey()).isEqualTo("hold.created");
		assertThat(dead.getMessageProperties().getXDeathHeader()).isNotEmpty();
		// It does not come back to the events queue.
		assertThat(rabbit.receive(RabbitTopologyConfig.QUEUE, 500)).isNull();
	}

	@Test
	void aMessageWithNoEventTypeGoesToTheDeadLetterQueueAtOnceWithoutRetries() {
		Message noType = MessageBuilder.withBody("fake".getBytes(StandardCharsets.UTF_8)).build();

		rabbit.send(RabbitTopologyConfig.EXCHANGE, "unknown.key", noType);

		// Well before the first retry wait would be over, and the handler was never called.
		Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
			Message dead = rabbit.receive(RabbitTopologyConfig.DEAD_LETTER_QUEUE, 200);
			assertThat(dead).isNotNull();
			assertThat(new String(dead.getBody(), StandardCharsets.UTF_8)).isEqualTo("fake");
			assertThat(dead.getMessageProperties().getReceivedRoutingKey()).isEqualTo("unknown.key");
		});
		assertThat(handler.calls.get()).isZero();
		assertThat(rabbit.receive(RabbitTopologyConfig.QUEUE, 500)).isNull();
	}
}
