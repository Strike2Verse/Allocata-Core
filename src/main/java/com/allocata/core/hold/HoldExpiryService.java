package com.allocata.core.hold;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;

/** Ends holds whose time has run out. Only the database is changed here, not Redis. */
@Service
public class HoldExpiryService {

	private final SeatHoldRepository holds;
	private final SeatRepository seats;
	private final OrderRepository orders;

	public HoldExpiryService(SeatHoldRepository holds, SeatRepository seats, OrderRepository orders) {
		this.holds = holds;
		this.seats = seats;
		this.orders = orders;
	}

	/**
	 * Marks one hold EXPIRED, cancels its PENDING order and marks its seat AVAILABLE, all or none.
	 * If two callers try at once, the seat version lets only one of them save.
	 *
	 * @return the expired hold, or empty if there was nothing to do: unknown, already ended or
	 *         not due yet
	 */
	@Transactional
	public Optional<ExpiredHold> expire(UUID holdId) {
		SeatHold hold = holds.findById(holdId).orElse(null);
		if (hold == null || hold.getStatus() != HoldStatus.ACTIVE || hold.getExpiresAt().isAfter(Instant.now())) {
			return Optional.empty();
		}

		Seat seat = seats.findById(hold.getSeatId()).orElseThrow();
		hold.expire();
		orders.findByHoldId(holdId).filter(order -> order.getStatus() == OrderStatus.PENDING).ifPresent(Order::cancel);
		if (seat.getStatus() == SeatStatus.HELD) {
			seat.free();
		}
		return Optional.of(new ExpiredHold(hold.getTenantId(), seat.getEventId(), seat.getId(), hold.getUserId()));
	}
}
