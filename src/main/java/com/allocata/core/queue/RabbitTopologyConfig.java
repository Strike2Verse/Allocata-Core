package com.allocata.core.queue;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The places in RabbitMQ that events travel through: one exchange that outbox events are sent to,
 * and one queue that receives all of them. Spring declares them when it first connects, and
 * declaring something that already exists with the same settings changes nothing.
 *
 * <p>Both are durable, so they survive a RabbitMQ restart. Retries and a dead-letter queue are
 * not here yet.
 */
@Configuration
public class RabbitTopologyConfig {

	/** Outbox events are sent here, with the event type as the routing key, like {@code hold.created}. */
	public static final String EXCHANGE = "allocata.events";

	/** Receives every event that is sent to the exchange. */
	public static final String QUEUE = "allocata.events.queue";

	/** In a topic exchange, {@code #} matches every routing key. */
	public static final String ALL_EVENTS = "#";

	@Bean
	TopicExchange eventsExchange() {
		return ExchangeBuilder.topicExchange(EXCHANGE).durable(true).build();
	}

	@Bean
	Queue eventsQueue() {
		return QueueBuilder.durable(QUEUE).build();
	}

	@Bean
	Binding eventsBinding(Queue eventsQueue, TopicExchange eventsExchange) {
		return BindingBuilder.bind(eventsQueue).to(eventsExchange).with(ALL_EVENTS);
	}
}
