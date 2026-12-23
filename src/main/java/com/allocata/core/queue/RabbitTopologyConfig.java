package com.allocata.core.queue;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The places in RabbitMQ that events travel through: an exchange that outbox events are sent to,
 * and a queue that receives all of them, plus a dead-letter exchange and queue for messages that
 * failed. Spring declares them when it first connects, and declaring something that already exists
 * with the same settings changes nothing.
 *
 * <p>All of them are durable, so they survive a RabbitMQ restart. A message that is rejected and not put
 * back goes to the dead-letter exchange, which puts it in the dead-letter queue, where it waits to
 * be read by a person. RabbitMQ will not change the settings of a queue that already exists, so
 * the old queue must be deleted before this one can be declared.
 */
@Configuration
public class RabbitTopologyConfig {

	/** Outbox events are sent here, with the event type as the routing key, like {@code hold.created}. */
	public static final String EXCHANGE = "allocata.events";

	/** Receives every event that is sent to the exchange. */
	public static final String QUEUE = "allocata.events.queue";

	/** Receives the messages that the events queue rejected and did not put back. */
	public static final String DEAD_LETTER_EXCHANGE = "allocata.events.dlx";

	/** Holds the dead messages until someone looks at them. */
	public static final String DEAD_LETTER_QUEUE = "allocata.events.dlq";

	/** In a topic exchange, {@code #} matches every routing key. */
	public static final String ALL_EVENTS = "#";

	@Bean
	TopicExchange eventsExchange() {
		return ExchangeBuilder.topicExchange(EXCHANGE).durable(true).build();
	}

	@Bean
	Queue eventsQueue() {
		// A rejected message is sent on to the dead-letter exchange, with its routing key unchanged.
		return QueueBuilder.durable(QUEUE).deadLetterExchange(DEAD_LETTER_EXCHANGE).build();
	}

	@Bean
	Binding eventsBinding() {
		return BindingBuilder.bind(eventsQueue()).to(eventsExchange()).with(ALL_EVENTS);
	}

	/** A fanout exchange ignores the routing key, so every dead message reaches the dead-letter queue. */
	@Bean
	FanoutExchange deadLetterExchange() {
		return ExchangeBuilder.fanoutExchange(DEAD_LETTER_EXCHANGE).durable(true).build();
	}

	@Bean
	Queue deadLetterQueue() {
		return QueueBuilder.durable(DEAD_LETTER_QUEUE).build();
	}

	@Bean
	Binding deadLetterBinding() {
		return BindingBuilder.bind(deadLetterQueue()).to(deadLetterExchange());
	}
}
