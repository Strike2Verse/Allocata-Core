package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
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
import com.allocata.core.queue.RabbitTopologyConfig;
import com.allocata.core.telemetry.TelemetryBus;
import com.allocata.core.telemetry.TelemetryEvent;
import com.allocata.core.telemetry.TelemetryListener;

/**
 * Checks that events sent to RabbitMQ reach the event bus, on a throwaway RabbitMQ. Only the RabbitMQ setup is
 * loaded, with no database, and no consumer, so the work queue keeps its messages. All data here is fake.
 */
@SpringBootTest(classes = { RabbitAutoConfiguration.class, RabbitTopologyConfig.class, RabbitOutboxPublisher.class,
		TelemetryBus.class, TelemetryListener.class },
		properties = { "allocata.outbox.publisher=rabbit", "allocata.telemetry.listener-enabled=true" })
@Testcontainers
class TelemetryFeedTest {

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

	@Autowired
	private AmqpAdmin admin;

	@Autowired
	private TelemetryBus bus;

	private final UUID tenantId = UUID.randomUUID();
	private final List<TelemetryEvent> received = new CopyOnWriteArrayList<>();
	private TelemetryBus.Subscription subscription;

	@BeforeEach
	void listen() {
		admin.purgeQueue(RabbitTopologyConfig.QUEUE);
		subscription = bus.subscribe(tenantId, received::add);
	}

	@AfterEach
	void stopListening() {
		subscription.close();
	}

	@Test
	void aPublishedEventReachesTheBusAndTheWorkQueueStillGetsIt() {
		UUID eventId = UUID.randomUUID();
		OutboxEvent event = new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
				"{\"note\":\"fake-payload-text\"}");
		ReflectionTestUtils.setField(event, "id", eventId);
		event.keepIds("fake-feed-1", null);

		publisher.publish(event);

		Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> received.size() == 1);
		TelemetryEvent seen = received.get(0);
		assertThat(seen.type()).isEqualTo("HOLD_CREATED");
		assertThat(seen.eventId()).isEqualTo(eventId.toString());
		assertThat(seen.correlationId()).isEqualTo("fake-feed-1");
		assertThat(seen.time()).isNotNull();
		assertThat(seen.toString()).doesNotContain("fake-payload-text");
		// The copy for the stream does not take the message away from the consumer.
		assertThat(rabbit.receive(RabbitTopologyConfig.QUEUE, 5000)).isNotNull();
	}

	@Test
	void anUnsafeCorrelationIdIsLeftOut() {
		send(tenantId.toString(), "bad id\nwith a new line");

		Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> received.size() == 1);
		assertThat(received.get(0).correlationId()).isNull();
	}

	@Test
	void aMessageWithoutAUsableTenantIsIgnored() {
		send(null, "fake-no-tenant");
		send("not-a-uuid", "fake-bad-tenant");
		send(tenantId.toString(), "fake-good");

		// Messages arrive in order, so when the last one is here the two before it have been handled.
		Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> !received.isEmpty());
		assertThat(received).extracting(TelemetryEvent::correlationId).containsExactly("fake-good");
	}

	/** Sends a message by hand, as someone outside the app could. A null tenant id leaves the header out. */
	private void send(String tenant, String correlationId) {
		var message = MessageBuilder.withBody("{}".getBytes(StandardCharsets.UTF_8))
				.setHeader("event-type", "FAKE_EVENT")
				.setHeader("correlation-id", correlationId);
		if (tenant != null) {
			message.setHeader("tenant-id", tenant);
		}
		Message built = message.build();
		rabbit.send(RabbitTopologyConfig.EXCHANGE, "fake.event", built);
	}
}
