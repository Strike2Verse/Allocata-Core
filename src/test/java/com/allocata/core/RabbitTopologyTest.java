package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.rabbitmq.client.GetResponse;

import com.allocata.core.queue.RabbitTopologyConfig;

/**
 * Checks on a throwaway RabbitMQ that the exchange and the queue exist, are durable, and are bound
 * together: a message sent to the exchange with any routing key ends up in the queue. Only the
 * RabbitMQ setup is loaded, with no database. All data here is fake.
 */
@SpringBootTest(classes = { RabbitAutoConfiguration.class, RabbitTopologyConfig.class })
@Testcontainers
class RabbitTopologyTest {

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
	private RabbitTemplate rabbit;

	@Autowired
	private AmqpAdmin admin;

	@Autowired
	private TopicExchange eventsExchange;

	@Autowired
	private Queue eventsQueue;

	@Autowired
	private FanoutExchange deadLetterExchange;

	@Autowired
	private Queue deadLetterQueue;

	@Test
	void theExchangeAndTheQueueAreDurable() {
		assertThat(eventsExchange.getName()).isEqualTo("allocata.events");
		assertThat(eventsExchange.isDurable()).isTrue();
		assertThat(eventsQueue.getName()).isEqualTo("allocata.events.queue");
		assertThat(eventsQueue.isDurable()).isTrue();
		assertThat(deadLetterExchange.getName()).isEqualTo("allocata.events.dlx");
		assertThat(deadLetterExchange.isDurable()).isTrue();
		assertThat(deadLetterQueue.getName()).isEqualTo("allocata.events.dlq");
		assertThat(deadLetterQueue.isDurable()).isTrue();
		// The events queue sends its rejected messages to the dead-letter exchange.
		assertThat(eventsQueue.getArguments()).containsEntry("x-dead-letter-exchange", "allocata.events.dlx");
	}

	@Test
	void bothExistInRabbitMq() {
		// The first call connects, and Spring declares the exchange and the queue on connecting.
		assertThat(admin.getQueueProperties(RabbitTopologyConfig.QUEUE)).isNotNull();
		assertThat(admin.getQueueProperties(RabbitTopologyConfig.DEAD_LETTER_QUEUE)).isNotNull();
		rabbit.execute(channel -> channel.exchangeDeclarePassive(RabbitTopologyConfig.DEAD_LETTER_EXCHANGE));
		// Asking for an exchange that does not exist makes RabbitMQ refuse, so this proves it exists.
		rabbit.execute(channel -> channel.exchangeDeclarePassive(RabbitTopologyConfig.EXCHANGE));
	}

	@Test
	void aMessageSentToTheExchangeWithAnyKeyEndsUpInTheQueue() {
		rabbit.convertAndSend(RabbitTopologyConfig.EXCHANGE, "hold.created", "fake-body");

		Message received = rabbit.receive(RabbitTopologyConfig.QUEUE, 5000);

		assertThat(received).isNotNull();
		assertThat(new String(received.getBody())).isEqualTo("fake-body");
	}

	@Test
	void aMessageRejectedWithoutBeingPutBackEndsUpInTheDeadLetterQueue() {
		rabbit.convertAndSend(RabbitTopologyConfig.EXCHANGE, "hold.created", "fake-poison");

		// Take the message from the events queue and reject it, without putting it back.
		rabbit.execute(channel -> {
			GetResponse response = channel.basicGet(RabbitTopologyConfig.QUEUE, false);
			assertThat(response).isNotNull();
			channel.basicReject(response.getEnvelope().getDeliveryTag(), false);
			return null;
		});

		Message dead = rabbit.receive(RabbitTopologyConfig.DEAD_LETTER_QUEUE, 5000);
		assertThat(dead).isNotNull();
		assertThat(new String(dead.getBody())).isEqualTo("fake-poison");
		// The routing key is kept, and RabbitMQ records why and where the message died.
		assertThat(dead.getMessageProperties().getReceivedRoutingKey()).isEqualTo("hold.created");
		assertThat(dead.getMessageProperties().getXDeathHeader()).isNotEmpty();
		// It is gone from the events queue.
		assertThat(rabbit.receive(RabbitTopologyConfig.QUEUE, 500)).isNull();
	}
}
