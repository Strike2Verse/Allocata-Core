package com.allocata.core.charge;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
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
import com.allocata.core.idempotency.IdempotencyKey;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;

/**
 * Pays an order. The payment is pretend: nothing leaves the app, and the ledger records the money.
 * The order, its hold, its seat, the ledger and the outbox change in one database transaction, so
 * they all change or none does. A paid seat is SOLD, and its hold is CONVERTED, so it can no
 * longer expire.
 *
 * <p>If a payment and the end of the same hold (the expiry sweep or a release) happen at the same
 * moment, the payment first locks the hold row, so the two cannot block each other in a deadlock.
 * If the other one saves first, the seat version makes sure only one of them wins, as it already
 * does for the expiry. The one that loses is refused.
 */
@Service
public class ChargeService {

	private final OrderRepository orders;
	private final SeatHoldRepository holds;
	private final SeatRepository seats;
	private final EventRepository events;
	private final ChargeRepository charges;
	private final LedgerService ledger;
	private final OutboxWriter outbox;
	private final TransactionTemplate transaction;

	public ChargeService(OrderRepository orders, SeatHoldRepository holds, SeatRepository seats,
			EventRepository events, ChargeRepository charges, LedgerService ledger, OutboxWriter outbox,
			PlatformTransactionManager transactionManager) {
		this.orders = orders;
		this.holds = holds;
		this.seats = seats;
		this.events = events;
		this.charges = charges;
		this.ledger = ledger;
		this.outbox = outbox;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	/**
	 * The answer to a payment request.
	 *
	 * @param charge the charge that pays the order
	 * @param repeated true if the order was already paid by an earlier request with the same key, so
	 *        nothing was changed this time
	 */
	public record Result(Charge charge, boolean repeated) {
	}

	/**
	 * Pays the buyer's order for its whole price. A repeat of a request (same buyer, same key, same
	 * order) changes nothing and returns the first charge.
	 *
	 * @throws ApiException {@code VALIDATION_FAILED} for a bad key or a key already used for another order,
	 *         {@code NOT_FOUND} if the order is not the buyer's, {@code INVALID_STATE_TRANSITION} if the order
	 *         is not pending or the event is not on sale, {@code HOLD_EXPIRED} if the hold has ended
	 */
	public Result charge(CurrentUser user, UUID orderId, String idempotencyKey) {
		IdempotencyKey.check(idempotencyKey);
		// The usual repeat: the key is already in the table, so nothing else is looked at.
		Optional<Charge> earlier = charges.findByTenantIdAndUserIdAndIdempotencyKey(user.tenantId(), user.userId(),
				idempotencyKey);
		if (earlier.isPresent()) {
			return repeat(earlier.get(), orderId);
		}
		try {
			return new Result(transaction.execute(status -> pay(user, orderId, idempotencyKey)), false);
		}
		catch (ApiException | OptimisticLockingFailureException | DataIntegrityViolationException e) {
			// Two requests with one key can arrive together. The one that lost fails in one of the ways above,
			// but the key is in the table by now, so the answer is the winner's charge, not an error.
			Optional<Charge> winner = charges.findByTenantIdAndUserIdAndIdempotencyKey(user.tenantId(),
					user.userId(), idempotencyKey);
			if (winner.isPresent()) {
				return repeat(winner.get(), orderId);
			}
			if (e instanceof ApiException api) {
				throw api;
			}
			// Something else changed the same seat or order at the same moment, and this payment lost.
			throw refusalAfterRace(orderId, e);
		}
	}

	/** A key belongs to one order. Using it again for the same order is a repeat, for another one it is a mistake. */
	private Result repeat(Charge earlier, UUID orderId) {
		if (!earlier.getOrderId().equals(orderId)) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED,
					"This Idempotency-Key was already used for another order");
		}
		return new Result(earlier, true);
	}

	/** Runs inside the transaction. Every change is saved at the end, or none is. */
	private Charge pay(CurrentUser user, UUID orderId, String idempotencyKey) {
		// Someone else's order, or one in another tenant, is NOT_FOUND, so it does not reveal that it exists.
		Order order = orders.findById(orderId)
				.filter(found -> found.getTenantId().equals(user.tenantId()) && found.getUserId().equals(user.userId()))
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Order not found"));
		if (order.getStatus() != OrderStatus.PENDING) {
			String reason = order.getStatus() == OrderStatus.PAID ? "This order is already paid"
					: "This order was cancelled and cannot be paid";
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, reason);
		}

		// The hold row is locked first, before anything is changed. A release or an expiry changes the hold
		// first too, so whoever gets the lock first goes on, and the other waits. Without this order the two
		// could each hold a row the other needs, and PostgreSQL would cancel one of them with a deadlock.
		SeatHold hold = holds.findByIdForUpdate(order.getHoldId()).orElseThrow();
		if (hold.getStatus() == HoldStatus.CONVERTED) {
			// Another payment of this order finished while this one waited for the lock.
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This order is already paid");
		}
		// The sweep runs only every few seconds, so the time is checked here as well.
		if (hold.getStatus() != HoldStatus.ACTIVE || !hold.getExpiresAt().isAfter(Instant.now())) {
			throw new ApiException(ErrorCode.HOLD_EXPIRED);
		}
		Seat seat = seats.findById(order.getSeatId()).orElseThrow();
		if (seat.getStatus() != SeatStatus.HELD) {
			// The hold ended a moment ago, after it was read.
			throw new ApiException(ErrorCode.HOLD_EXPIRED);
		}
		Event event = events.findByIdAndTenantId(seat.getEventId(), user.tenantId()).orElseThrow();
		if (event.getStatus() != EventStatus.ON_SALE) {
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This event is not on sale");
		}

		order.pay();
		hold.convert();
		seat.sell();
		// A free order moves no money, and the ledger refuses an amount of zero.
		UUID ledgerTransactionId = order.getPriceCents() > 0
				? ledger.post(user.tenantId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, order.getPriceCents())
				: null;
		// Saved at once, so a seat that was changed meanwhile, or a second payment of the order, fails here.
		Charge charge = charges.saveAndFlush(new Charge(user.tenantId(), user.userId(), order.getId(),
				order.getPriceCents(), ledgerTransactionId, idempotencyKey));

		// Ids and the price only, no personal data. A relay sends it later.
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("order_id", order.getId());
		details.put("charge_id", charge.getId());
		details.put("hold_id", hold.getId());
		details.put("seat_id", seat.getId());
		details.put("event_id", seat.getEventId());
		details.put("buyer_id", user.userId());
		details.put("price_cents", order.getPriceCents());
		outbox.add(user.tenantId(), OutboxEventTypes.ORDER_PAID, order.getId(), details);
		return charge;
	}

	/**
	 * Says why a payment lost. If the order is paid, another payment won. If it is cancelled, the hold
	 * ended first. Any other reason is not understood here, so it is passed on as the error it is.
	 */
	private RuntimeException refusalAfterRace(UUID orderId, RuntimeException cause) {
		OrderStatus now = orders.findById(orderId).map(Order::getStatus).orElse(null);
		if (now == OrderStatus.PAID) {
			return new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This order is already paid");
		}
		if (now == OrderStatus.CANCELLED) {
			return new ApiException(ErrorCode.HOLD_EXPIRED, "The seat hold has just ended");
		}
		return cause;
	}
}
