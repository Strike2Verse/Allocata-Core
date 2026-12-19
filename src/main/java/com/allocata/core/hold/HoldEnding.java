package com.allocata.core.hold;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;

/**
 * What follows when a hold has just ended, whether by expiring or by being released: its
 * PENDING order is cancelled and its seat is free again, and the outbox gets an event for the
 * hold and one for the order. It runs inside the caller's transaction, so the changes and the
 * events are saved together or not at all.
 */
@Component
class HoldEnding {

	private final SeatRepository seats;
	private final OrderRepository orders;
	private final OutboxWriter outbox;

	HoldEnding(SeatRepository seats, OrderRepository orders, OutboxWriter outbox) {
		this.seats = seats;
		this.orders = orders;
		this.outbox = outbox;
	}

	EndedHold finish(SeatHold hold) {
		Seat seat = seats.findById(hold.getSeatId()).orElseThrow();
		String holdEvent = holdEventType(hold);

		// Ids only, no personal data. A relay sends the events later.
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("hold_id", hold.getId());
		details.put("seat_id", seat.getId());
		details.put("event_id", seat.getEventId());
		details.put("buyer_id", hold.getUserId());
		outbox.add(hold.getTenantId(), holdEvent, hold.getId(), details);

		orders.findByHoldId(hold.getId()).filter(order -> order.getStatus() == OrderStatus.PENDING)
				.ifPresent(order -> {
					order.cancel();
					Map<String, Object> orderDetails = new LinkedHashMap<>(details);
					orderDetails.put("order_id", order.getId());
					orderDetails.put("reason", holdEvent);
					outbox.add(order.getTenantId(), OutboxEventTypes.ORDER_CANCELLED, order.getId(), orderDetails);
				});
		if (seat.getStatus() == SeatStatus.HELD) {
			seat.free();
		}
		return new EndedHold(hold.getTenantId(), seat.getEventId(), seat.getId(), hold.getUserId());
	}

	/** The event follows the status the hold has just been given. */
	private static String holdEventType(SeatHold hold) {
		return switch (hold.getStatus()) {
			case EXPIRED -> OutboxEventTypes.HOLD_EXPIRED;
			case RELEASED -> OutboxEventTypes.HOLD_RELEASED;
			default -> throw new IllegalStateException("A hold that has not ended cannot be finished: " + hold.getStatus());
		};
	}
}
