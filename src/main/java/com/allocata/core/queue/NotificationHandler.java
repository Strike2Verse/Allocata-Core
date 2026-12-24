package com.allocata.core.queue;

import java.util.UUID;

import com.allocata.core.notification.Notification;
import com.allocata.core.notification.NotificationSender;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tells a buyer who was promoted from the waitlist that a seat is held for them. It reacts to
 * {@code WAITLIST_PROMOTED} only and ignores every other event.
 *
 * <p>The event holds ids and a time, no email address. The handler looks the buyer up in the
 * database, in the tenant of the event, so an event can never reach a user of another tenant. The
 * address and the text are never logged.
 *
 * <p>Nothing is caught here. If the buyer is unknown or the event is incomplete, the event can
 * never work, so the handler throws and the message goes through the retries to the dead-letter
 * queue. If the provider is down, or the breaker is open, the send throws as well, and the same
 * retries try the message again later.
 */
public class NotificationHandler implements OutboxEventHandler {

	private final UserRepository users;
	private final NotificationSender sender;
	private final JsonMapper json;

	public NotificationHandler(UserRepository users, NotificationSender sender, JsonMapper json) {
		this.users = users;
		this.sender = sender;
		this.json = json;
	}

	@Override
	public void handle(ReceivedEvent event) {
		if (!OutboxEventTypes.WAITLIST_PROMOTED.equals(event.type())) {
			return;
		}
		UUID tenantId = uuid(event.tenantId(), "tenant id");
		JsonNode payload = json.readTree(event.payload());
		UUID buyerId = uuid(payload.path("buyer_id").asString(null), "buyer_id");
		String expiresAt = payload.path("expires_at").asString(null);
		if (expiresAt == null || expiresAt.isBlank()) {
			throw new IllegalArgumentException("The promotion event has no expires_at");
		}

		User buyer = users.findById(buyerId).filter(user -> user.getTenantId().equals(tenantId))
				.orElseThrow(() -> new IllegalArgumentException("The promoted buyer is not a user of this tenant"));

		sender.send(new Notification(buyer.getEmail(), "A seat is held for you",
				"A seat is held for you until " + expiresAt
						+ ". Check out before then, or the seat goes to the next buyer in line."));
	}

	private static UUID uuid(String text, String what) {
		try {
			return UUID.fromString(text);
		}
		catch (IllegalArgumentException | NullPointerException e) {
			throw new IllegalArgumentException("The promotion event has no usable " + what, e);
		}
	}
}
