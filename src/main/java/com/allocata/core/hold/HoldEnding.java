package com.allocata.core.hold;

import org.springframework.stereotype.Component;

import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;

/**
 * What follows when a hold has just ended, whether by expiring or by being released: its
 * PENDING order is cancelled and its seat is free again. It runs inside the caller's transaction.
 */
@Component
class HoldEnding {

	private final SeatRepository seats;
	private final OrderRepository orders;

	HoldEnding(SeatRepository seats, OrderRepository orders) {
		this.seats = seats;
		this.orders = orders;
	}

	EndedHold finish(SeatHold hold) {
		Seat seat = seats.findById(hold.getSeatId()).orElseThrow();
		orders.findByHoldId(hold.getId()).filter(order -> order.getStatus() == OrderStatus.PENDING)
				.ifPresent(Order::cancel);
		if (seat.getStatus() == SeatStatus.HELD) {
			seat.free();
		}
		return new EndedHold(hold.getTenantId(), seat.getEventId(), seat.getId(), hold.getUserId());
	}
}
