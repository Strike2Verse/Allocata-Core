package com.allocata.core.outbox;

/**
 * The names of the events written to the outbox. The table keeps the name as plain text, so a
 * name is only a constant here. Later steps write each one in the same transaction as the change.
 */
public final class OutboxEventTypes {

	public static final String HOLD_CREATED = "HOLD_CREATED";
	public static final String HOLD_EXPIRED = "HOLD_EXPIRED";
	public static final String HOLD_RELEASED = "HOLD_RELEASED";
	public static final String ORDER_CREATED = "ORDER_CREATED";
	public static final String ORDER_CANCELLED = "ORDER_CANCELLED";
	public static final String ORDER_PAID = "ORDER_PAID";
	public static final String WAITLIST_PROMOTED = "WAITLIST_PROMOTED";

	private OutboxEventTypes() {
	}
}
