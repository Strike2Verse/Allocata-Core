package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.AmqpAdmin;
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
 * Checks the consumer's retries on a throwaway RabbitMQ: a handler that fails a few times and then
 * works gets the message again until it succeeds, and a handler that never works is called the
 * set number of times and then left alone. The waits are short here so the test is quick. Only
 * the RabbitMQ setup is loaded, with no database. All data here is fake.
 */
@SpringBootTest(classes = { RabbitAutoConfiguration.class, RabbitTopologyConfig.class, RabbitOutboxPublisher.class,
		OutboxEventConsumer.class, ConsumerRetryConfig.class, ConsumerRetryTest.HandlerConfig.class },
		properties = { "allocata.outbox.publisher=rabbit", "allocata.queue.consumer-enabled=true",
				// 5 tries in all (the first and 4 retries), waiting 100, 200, 400 and 800 ms.
				"spring.rabbitmq.listener.simple.retry.enabled=true",
				"spring.rabbitmq.listener.simple.retry.max-retries=4",
				"spring.rabbitmq.listener.simple.retry.initial-interval=100ms",
				"spring.rabbitmq.listener.simple.retry.multiplier=2",
				"spring.rabbitmq.listener.simple.retry.max-interval=1s" })
@Testcontainers
class ConsumerRetryTest {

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

	/** Counts its calls, and throws for the first {@code failFirst} of them. */
	static class FlakyHandler implements OutboxEventHandler {

		final AtomicInteger calls = new AtomicInteger();
		volatile int failFirst;
		/** The correlation id in the logging context at each call. */
		final List<String> correlationIds = new CopyOnWriteArrayList<>();

		@Override
		public void handle(ReceivedEvent event) {
			correlationIds.add(String.valueOf(MDC.get("correlationId")));
			if (calls.incrementAndGet() <= failFirst) {
				throw new IllegalStateException("the handler is having a bad moment");
			}
		}
	}

	@TestConfiguration
	static class HandlerConfig {
		@Bean
		FlakyHandler flakyHandler() {
			return new FlakyHandler();
		}
	}

	@Autowired
	private FlakyHandler handler;

	@Autowired
	private RabbitOutboxPublisher publisher;

	@Autowired
	private RabbitTemplate rabbit;

	@Autowired
	private AmqpAdmin admin;

	@BeforeEach
	void reset() {
		handler.calls.set(0);
		handler.failFirst = 0;
		handler.correlationIds.clear();
		admin.purgeQueue(RabbitTopologyConfig.QUEUE);
		admin.purgeQueue(RabbitTopologyConfig.DEAD_LETTER_QUEUE);
	}

	@Test
	void aHandlerThatFailsTwiceSucceedsOnTheThirdTry() {
		handler.failFirst = 2;

		publisher.publish(newEvent());

		Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> handler.calls.get() == 3);
		// It worked on the third call, so there is no fourth one and nothing was given up on.
		sleep(1500);
		assertThat(handler.calls.get()).isEqualTo(3);
		assertThat(rabbit.receive(RabbitTopologyConfig.DEAD_LETTER_QUEUE, 500)).isNull();
	}

	@Test
	void aHandlerThatNeverWorksIsCalledFiveTimesAndNoMore() {
		handler.failFirst = Integer.MAX_VALUE;

		publisher.publish(newEvent());

		Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> handler.calls.get() == 5);
		// If more tries were allowed, the sixth would come after the longest wait, 800 ms.
		sleep(2000);
		assertThat(handler.calls.get()).isEqualTo(5);
	}

	@Test
	void aRetriedMessageStillHasItsIdsOnEveryTry() {
		handler.failFirst = 2;
		OutboxEvent event = newEvent();
		event.keepIds("fake-retry-1", null);

		publisher.publish(event);

		Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> handler.calls.get() == 3);
		assertThat(handler.correlationIds).containsExactly("fake-retry-1", "fake-retry-1", "fake-retry-1");
	}

	private static OutboxEvent newEvent() {
		OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
				"{\"note\":\"fake-payload-text\"}");
		ReflectionTestUtils.setField(event, "id", UUID.randomUUID());
		return event;
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
