package com.allocata.core.order;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;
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
	private final OutboxWriter outbox;
	private final TransactionTemplate transaction;

	public OrderService(SeatHoldRepository holds, SeatRepository seats, EventRepository events,
			OrderRepository orders, OutboxWriter outbox, PlatformTransactionManager transactionManager) {
		this.holds = holds;
		this.seats = seats;
		this.events = events;
		this.orders = orders;
		this.outbox = outbox;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	/**
	 * The order and its ORDER_CREATED event are saved in one transaction, so both exist or neither
	 * does. Asking again for the same hold returns the order that exists, with no second event, also
	 * when two requests arrive together: the database allows one order per hold, and the request that
	 * loses is rolled back before it writes an event.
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
			order = create(user, seat, holdId);
		}
		return OrderResponse.from(order, hold.getExpiresAt());
	}

	/** Saves the order and its event together. */
	private Order create(CurrentUser user, Seat seat, UUID holdId) {
		try {
			return transaction.execute(status -> {
				// Saved at once, so a second order for the same hold fails here, before any event is written.
				Order saved = orders.saveAndFlush(
						new Order(user.tenantId(), user.userId(), seat.getId(), holdId, seat.getPriceCents()));

				// Ids and the price only, no personal data. A relay sends it later.
				Map<String, Object> details = new LinkedHashMap<>();
				details.put("order_id", saved.getId());
				details.put("hold_id", holdId);
				details.put("seat_id", seat.getId());
				details.put("event_id", seat.getEventId());
				details.put("buyer_id", user.userId());
				details.put("price_cents", seat.getPriceCents());
				outbox.add(user.tenantId(), OutboxEventTypes.ORDER_CREATED, saved.getId(), details);
				return saved;
			});
		}
		catch (DataIntegrityViolationException e) {
			// A second request created it a moment before.
			return orders.findByHoldId(holdId).orElseThrow(() -> e);
		}
	}
}
