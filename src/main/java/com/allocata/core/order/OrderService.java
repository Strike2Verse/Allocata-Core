package com.allocata.core.order;

import java.time.Instant;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;

/**
 * Turns a hold into an order. The hold stays ACTIVE, so it still expires on time, and paying it
 * comes in a later phase.
 */
@Service
public class OrderService {

	private final SeatHoldRepository holds;
	private final SeatRepository seats;
	private final EventRepository events;
	private final OrderRepository orders;

	public OrderService(SeatHoldRepository holds, SeatRepository seats, EventRepository events,
			OrderRepository orders) {
		this.holds = holds;
		this.seats = seats;
		this.events = events;
		this.orders = orders;
	}

	/**
	 * The order is saved with one statement, so no transaction is needed. Asking again for the same
	 * hold returns the order that exists, also when two requests arrive together: the database
	 * allows one order per hold.
	 */
	public OrderResponse checkout(CurrentUser user, UUID holdId) {
		// Someone else's hold, or one in another tenant, is NOT_FOUND, so it does not reveal that it exists.
		SeatHold hold = holds.findById(holdId)
				.filter(found -> found.getTenantId().equals(user.tenantId()) && found.getUserId().equals(user.userId()))
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Hold not found"));

		// The sweep runs only every few seconds, so the time is checked here as well.
		if (hold.getStatus() != HoldStatus.ACTIVE || !hold.getExpiresAt().isAfter(Instant.now())) {
			throw new ApiException(ErrorCode.HOLD_EXPIRED);
		}

		Seat seat = seats.findById(hold.getSeatId()).orElseThrow();
		Event event = events.findByIdAndTenantId(seat.getEventId(), user.tenantId()).orElseThrow();
		if (event.getStatus() != EventStatus.ON_SALE) {
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This event is not on sale");
		}

		Order order = orders.findByHoldId(holdId).orElse(null);
		if (order == null) {
			try {
				order = orders.saveAndFlush(
						new Order(user.tenantId(), user.userId(), seat.getId(), holdId, seat.getPriceCents()));
			}
			catch (DataIntegrityViolationException e) {
				// A second request created it a moment before.
				order = orders.findByHoldId(holdId).orElseThrow(() -> e);
			}
		}
		return OrderResponse.from(order, hold.getExpiresAt());
	}
}
