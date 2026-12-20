package com.allocata.core.outbox;

/**
 * Sends one outbox event to whoever needs to hear about it. The relay calls it for each
 * event it claims, so the relay does not care where the event goes: for now the event is only
 * logged, and later it is sent to RabbitMQ.
 */
public interface OutboxPublisher {

	/**
	 * Sends the event. If it cannot be sent, this throws a {@link RuntimeException}, and the
	 * relay leaves the event PENDING to be tried again.
	 */
	void publish(OutboxEvent event);
}
