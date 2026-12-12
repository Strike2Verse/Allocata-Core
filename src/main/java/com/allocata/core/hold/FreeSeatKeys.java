package com.allocata.core.hold;

import java.util.Objects;
import java.util.UUID;

/**
 * The names of the Redis keys that hold the free seats. Each event has one set containing the
 * ids of its free seats. The name is built only here, so the code that fills the set and the
 * code that claims from it cannot disagree.
 */
public final class FreeSeatKeys {

	private FreeSeatKeys() {
	}

	/**
	 * For example {@code allocata:tenant:<tenantId>:event:<eventId>:free_seats}. The tenant is
	 * part of the name, so one organizer's event id can never reach another organizer's seats.
	 */
	public static String forEvent(UUID tenantId, UUID eventId) {
		// A missing id would silently give a key containing "null" that different events share.
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(eventId, "eventId");
		return "allocata:tenant:" + tenantId + ":event:" + eventId + ":free_seats";
	}
}
