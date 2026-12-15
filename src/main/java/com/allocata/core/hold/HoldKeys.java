package com.allocata.core.hold;

import java.util.Objects;
import java.util.UUID;

/**
 * The names of the Redis keys that track which buyers currently hold a seat for an event.
 * One set per event holds the buyer ids, scoped by tenant and event just like
 * {@link FreeSeatKeys}.
 */
public final class HoldKeys {

	private HoldKeys() {
	}

	/**
	 * For example {@code allocata:tenant:<tenantId>:event:<eventId>:holders}. Keeping both ids in
	 * the key prevents one organizer's event from colliding with another's.
	 */
	public static String forEvent(UUID tenantId, UUID eventId) {
		// Reject missing ids early instead of building a key with "null" that events could share.
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(eventId, "eventId");
		return "allocata:tenant:" + tenantId + ":event:" + eventId + ":holders";
	}
}
