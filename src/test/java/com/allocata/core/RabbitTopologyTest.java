package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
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
	private TopicExchange exchange;

	@Autowired
	private Queue queue;

	@Test
	void theExchangeAndTheQueueAreDurable() {
		assertThat(exchange.getName()).isEqualTo("allocata.events");
		assertThat(exchange.isDurable()).isTrue();
		assertThat(queue.getName()).isEqualTo("allocata.events.queue");
		assertThat(queue.isDurable()).isTrue();
	}

	@Test
	void bothExistInRabbitMq() {
		// The first call connects, and Spring declares the exchange and the queue on connecting.
		assertThat(admin.getQueueProperties(RabbitTopologyConfig.QUEUE)).isNotNull();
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
}
