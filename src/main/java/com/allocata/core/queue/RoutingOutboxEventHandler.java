package com.allocata.core.queue;

import java.util.List;

/**
 * Hands each event to several handlers, one after another, so the consumer can do more than one
 * thing for an event. A handler that does not care about the event type ignores it. If one
 * throws, the rest are not called and the whole event is tried again later.
 */
public class RoutingOutboxEventHandler implements OutboxEventHandler {

	private final List<OutboxEventHandler> handlers;

	public RoutingOutboxEventHandler(List<OutboxEventHandler> handlers) {
		this.handlers = List.copyOf(handlers);
	}

	@Override
	public void handle(ReceivedEvent event) {
		for (OutboxEventHandler handler : handlers) {
			handler.handle(event);
		}
	}
}
