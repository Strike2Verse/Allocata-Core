package com.allocata.core.queue;

/**
 * Does the work for one received event, such as sending an email or telling the waitlist. If it
 * throws, the consumer tries the event again later, so a handler can fail and be called again for
 * the same event. It can also be called twice for an event that was sent twice.
 */
public interface OutboxEventHandler {

	void handle(ReceivedEvent event);

	/** Names this handler, so that each handler remembers on its own which events it has handled. */
	default String name() {
		return getClass().getSimpleName();
	}
}
