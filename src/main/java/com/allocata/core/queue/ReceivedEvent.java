package com.allocata.core.queue;

/**
 * An event as the consumer received it from RabbitMQ: its type, the ids from the headers, and
 * the payload as JSON text.
 */
public record ReceivedEvent(String type, String eventId, String tenantId, String payload) {
}
