package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.allocata.core.chaos.ConsumerPauseJob;
import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.RabbitOutboxPublisher;
import com.allocata.core.queue.OutboxEventConsumer;
import com.allocata.core.queue.OutboxEventHandler;
import com.allocata.core.queue.RabbitTopologyConfig;
import com.allocata.core.queue.ReceivedEvent;

/**
 * Checks the paused consumer fault on a throwaway RabbitMQ: while it is on the events wait in the queue, and when it
 * ends each of them is handled and none goes to the dead-letter queue. The test calls the job itself, instead of
 * waiting for the schedule. All data here is fake.
 */
@SpringBootTest(classes = { RabbitAutoConfiguration.class, RabbitTopologyConfig.class, RabbitOutboxPublisher.class,
		OutboxEventConsumer.class, FaultStore.class, ConsumerPauseJob.class, ConsumerPauseTest.HandlerConfig.class },
		properties = { "allocata.outbox.publisher=rabbit", "allocata.queue.consumer-enabled=true" })
@ActiveProfiles("chaos")
@Testcontainers
class ConsumerPauseTest {

	@Container
	static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4-alpine")
			.withExposedPorts(5672)
			.waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

	@DynamicPropertySource
	static void rabbitProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
		registry.add("spring.rabbitmq.username", () -> "guest");
		registry.add("spring.rabbitmq.password", () -> "guest");
	}

	/** Writes down each event it gets, taking a little time over it. */
	static class RecordingHandler implements OutboxEventHandler {

		final List<String> handled = new CopyOnWriteArrayList<>();
		volatile long millisEach;

		@Override
		public void handle(ReceivedEvent event) {
			handled.add(event.eventId());
			try {
				Thread.sleep(millisEach);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	@TestConfiguration
	static class HandlerConfig {
		@Bean
		RecordingHandler recordingHandler() {
			return new RecordingHandler();
		}
	}

	@Autowired
	private RecordingHandler handler;

	@Autowired
	private RabbitOutboxPublisher publisher;

	@Autowired
	private RabbitTemplate rabbit;

	@Autowired
	private AmqpAdmin admin;

	@Autowired
	private FaultStore faults;

	@Autowired
	private ConsumerPauseJob job;

	@BeforeEach
	void reset() {
		admin.purgeQueue(RabbitTopologyConfig.QUEUE);
		admin.purgeQueue(RabbitTopologyConfig.DEAD_LETTER_QUEUE);
		handler.handled.clear();
		handler.millisEach = 0;
	}

	@AfterEach
	void endTheFault() {
		faults.stop(FaultType.PAUSE_CONSUMER);
		job.check();
	}

	@Test
	void eventsWaitInTheQueueWhileTheConsumerIsPausedAndAreHandledAfterwards() {
		pause();
		List<String> sent = publish(3);

		Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> waiting() == 3);
		assertThat(handler.handled).isEmpty();

		faults.stop(FaultType.PAUSE_CONSUMER);
		job.check();

		Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> handler.handled.size() == 3);
		assertThat(handler.handled).containsExactlyElementsOf(sent);
		assertThat(rabbit.receive(RabbitTopologyConfig.DEAD_LETTER_QUEUE, 500)).isNull();
	}

	@Test
	void pausingInTheMiddleOfManyEventsPutsTheRestBackInTheQueue() {
		handler.millisEach = 300;
		List<String> sent = publish(10);
		Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> !handler.handled.isEmpty());

		pause();

		int handledBeforeThePause = handler.handled.size();
		assertThat(handledBeforeThePause).isLessThan(10);
		Awaitility.await().atMost(Duration.ofSeconds(10))
				.until(() -> waiting() == 10 - handledBeforeThePause);

		handler.millisEach = 0;
		faults.stop(FaultType.PAUSE_CONSUMER);
		job.check();

		Awaitility.await().atMost(Duration.ofSeconds(15)).until(() -> handler.handled.size() == 10);
		assertThat(handler.handled).containsExactlyInAnyOrderElementsOf(sent);
	}

	private void pause() {
		faults.start(FaultType.PAUSE_CONSUMER, Duration.ofMinutes(1));
		job.check();
	}

	private long waiting() {
		return admin.getQueueInfo(RabbitTopologyConfig.QUEUE).getMessageCount();
	}

	private List<String> publish(int count) {
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			OutboxEvent event = new OutboxEvent(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(),
					"{\"note\":\"fake-payload-text\"}");
			UUID id = UUID.randomUUID();
			ReflectionTestUtils.setField(event, "id", id);
			publisher.publish(event);
			ids.add(id.toString());
		}
		return ids;
	}
}
