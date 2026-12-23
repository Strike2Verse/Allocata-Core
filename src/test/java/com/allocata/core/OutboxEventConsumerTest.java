package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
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
import com.allocata.core.queue.ConsumerRetryConfig;
import com.allocata.core.queue.LoggingOutboxEventHandler;
import com.allocata.core.queue.OutboxEventConsumer;
import com.allocata.core.queue.RabbitTopologyConfig;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Checks the consumer on a throwaway RabbitMQ: an event sent by the publisher is received and its
 * type and ids are logged, never the body, and a message with no event type is rejected once and
 * does not come back. Only the RabbitMQ setup is loaded, with no database. All data here is fake.
 */
@SpringBootTest(classes = { RabbitAutoConfiguration.class, RabbitTopologyConfig.class, RabbitOutboxPublisher.class,
		OutboxEventConsumer.class, LoggingOutboxEventHandler.class, ConsumerRetryConfig.class },
		properties = { "allocata.outbox.publisher=rabbit", "allocata.queue.consumer-enabled=true" })
@Testcontainers
class OutboxEventConsumerTest {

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

	private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
	private Logger logger;

	@BeforeEach
	void startCapturing() {
		logger = (Logger) LoggerFactory.getLogger(OutboxEventConsumer.class);
		logged.start();
		logger.addAppender(logged);
	}

	@AfterEach
	void stopCapturing() {
		logger.detachAppender(logged);
	}

	@Test
	void anEventIsReceivedAndItsTypeAndIdsAreLoggedButNotTheBody() {
		UUID eventId = UUID.randomUUID();
		UUID tenantId = UUID.randomUUID();
		OutboxEvent event = new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
				"{\"note\":\"fake-payload-text\"}");
		ReflectionTestUtils.setField(event, "id", eventId);

		publisher.publish(event);

		Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(lines()).hasSize(1));
		String line = lines().get(0);
		assertThat(line).contains("HOLD_CREATED", eventId.toString(), tenantId.toString());
		assertThat(line).doesNotContain("fake-payload-text");
	}

	@Test
	void aMessageWithNoEventTypeIsRejectedOnceAndDoesNotComeBack() throws InterruptedException {
		Message bad = MessageBuilder.withBody("fake".getBytes(StandardCharsets.UTF_8)).build();

		rabbit.send(RabbitTopologyConfig.EXCHANGE, "unknown.key", bad);

		Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(lines()).hasSize(1));
		assertThat(lines().get(0)).contains("Rejected a message with no event type", "unknown.key");
		// If the message were put back, it would be rejected again within moments.
		Thread.sleep(1500);
		assertThat(lines()).hasSize(1);
	}

	private List<String> lines() {
		return List.copyOf(logged.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
	}
}
