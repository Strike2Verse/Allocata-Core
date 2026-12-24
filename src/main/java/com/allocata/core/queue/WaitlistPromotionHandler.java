package com.allocata.core.queue;

import java.util.Set;
import java.util.UUID;

import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.waitlist.WaitlistPromotionService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Promotes one buyer of the waitlist when a hold ends and its seat is free again, and holds that
 * seat for them. It reacts to
 * {@code HOLD_EXPIRED} and {@code HOLD_RELEASED} only. {@code ORDER_CANCELLED} follows the same
 * ending, so reacting to it as well would promote two buyers for one seat. Every other event is
 * ignored.
 *
 * <p>The tenant comes from the event's header, and the event id, the freed seat and the buyer
 * whose hold ended from its payload. An ending event
 * without them can never work, so the handler throws and the message is tried again and then
 * sent to the dead-letter queue.
 */
public class WaitlistPromotionHandler implements OutboxEventHandler {

	private static final Set<String> SEAT_FREED = Set.of(OutboxEventTypes.HOLD_EXPIRED, OutboxEventTypes.HOLD_RELEASED);

	private final WaitlistPromotionService promotion;
	private final JsonMapper json;

	public WaitlistPromotionHandler(WaitlistPromotionService promotion, JsonMapper json) {
		this.promotion = promotion;
		this.json = json;
	}

	@Override
	public void handle(ReceivedEvent event) {
		if (!SEAT_FREED.contains(event.type())) {
			return;
		}
		UUID tenantId = uuid(event.tenantId(), "tenant id");
		JsonNode payload = json.readTree(event.payload());
		UUID eventId = uuid(payload.path("event_id").asString(null), "event_id");
		UUID seatId = uuid(payload.path("seat_id").asString(null), "seat_id");
		UUID buyerId = uuid(payload.path("buyer_id").asString(null), "buyer_id");
		// The buyer whose hold ended may have been a promoted one who missed the claim window.
		// Then the seat goes to the next buyer in line.
		promotion.expirePromotion(tenantId, eventId, buyerId);
		promotion.promoteNext(tenantId, eventId, seatId);
	}

	private static UUID uuid(String text, String what) {
		try {
			return UUID.fromString(text);
		}
		catch (IllegalArgumentException | NullPointerException e) {
			throw new IllegalArgumentException("The ending event has no usable " + what, e);
		}
	}
}
