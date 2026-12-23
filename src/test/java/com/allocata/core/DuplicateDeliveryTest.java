package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.RabbitOutboxPublisher;
import com.allocata.core.queue.DeduplicatingOutboxEventHandler;
import com.allocata.core.queue.LoggingOutboxEventHandler;
import com.allocata.core.queue.OutboxEventConsumer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The same event delivered twice through a real RabbitMQ is handled once, on throwaway PostgreSQL,
 * Redis and RabbitMQ containers: the consumer receives it twice, the handler runs for the first
 * copy, and the second is skipped. All data here is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.holds.sweep-delay=1h", "allocata.outbox.publisher=rabbit", "allocata.queue.consumer-enabled=true" })
@Testcontainers
class DuplicateDeliveryTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	@Container
	static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4-alpine")
			.withExposedPorts(5672)
			.waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

	/** Points the app and Flyway at the containers instead of the local stack. */
	@DynamicPropertySource
	static void serviceProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
		registry.add("spring.data.redis.host", REDIS::getHost);
		registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
		registry.add("spring.rabbitmq.username", () -> "guest");
		registry.add("spring.rabbitmq.password", () -> "guest");
	}

	@Autowired
	private RabbitOutboxPublisher publisher;

	private final ListAppender<ILoggingEvent> received = new ListAppender<>();
	private final ListAppender<ILoggingEvent> handled = new ListAppender<>();
	private final ListAppender<ILoggingEvent> skipped = new ListAppender<>();

	@BeforeEach
	void startCapturing() {
		attach(OutboxEventConsumer.class, received);
		attach(LoggingOutboxEventHandler.class, handled);
		attach(DeduplicatingOutboxEventHandler.class, skipped);
	}

	@AfterEach
	void stopCapturing() {
		detach(OutboxEventConsumer.class, received);
		detach(LoggingOutboxEventHandler.class, handled);
		detach(DeduplicatingOutboxEventHandler.class, skipped);
	}

	@Test
	void theSameEventDeliveredTwiceIsHandledOnce() {
		UUID eventId = UUID.randomUUID();
		OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), "{}");
		ReflectionTestUtils.setField(event, "id", eventId);

		// The relay sends at least once, so the same event can be published twice.
		publisher.publish(event);
		publisher.publish(event);

		Awaitility.await().atMost(Duration.ofSeconds(20))
				.untilAsserted(() -> assertThat(lines(received)).hasSize(2));
		Awaitility.await().atMost(Duration.ofSeconds(10))
				.untilAsserted(() -> assertThat(lines(skipped)).hasSize(1));
		assertThat(lines(handled)).hasSize(1);
		assertThat(lines(handled).get(0)).contains("HOLD_CREATED", eventId.toString());
		assertThat(lines(skipped).get(0)).contains(eventId.toString());
	}

	private static void attach(Class<?> owner, ListAppender<ILoggingEvent> appender) {
		appender.start();
		((Logger) LoggerFactory.getLogger(owner)).addAppender(appender);
	}

	private static void detach(Class<?> owner, ListAppender<ILoggingEvent> appender) {
		((Logger) LoggerFactory.getLogger(owner)).detachAppender(appender);
	}

	private static List<String> lines(ListAppender<ILoggingEvent> appender) {
		return List.copyOf(appender.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
	}
}
