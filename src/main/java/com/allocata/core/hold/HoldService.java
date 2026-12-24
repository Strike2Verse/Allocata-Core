package com.allocata.core.hold;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventStatus;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;

/**
 * Holds a seat for a buyer. Redis decides who gets the seat, then PostgreSQL saves the hold as
 * the durable record. If saving fails, the claim in Redis is undone.
 *
 * <p>Redis is asked first, so a request that loses costs no database read. This is safe because
 * the Redis keys hold the tenant id and the event id, and only the free seats of an event on sale
 * are in them: a claim can only succeed for a real seat of that tenant, and the transaction checks
 * the event and the seat again. A refused request is always {@code SEATS_SOLD_OUT}, because Redis
 * cannot tell a taken seat from an event or seat that does not exist.
 */
@Service
public class HoldService {

	private static final Duration HOLD_TIME = Duration.ofMinutes(10);

	private final EventRepository eventRepository;
	private final SeatRepository seats;
	private final SeatHoldRepository holds;
	private final SeatClaimer claimer;
	private final OutboxWriter outbox;
	private final TransactionTemplate transaction;

	public HoldService(EventRepository eventRepository, SeatRepository seats, SeatHoldRepository holds, SeatClaimer claimer,
			OutboxWriter outbox, PlatformTransactionManager transactionManager) {
		this.eventRepository = eventRepository;
		this.seats = seats;
		this.holds = holds;
		this.claimer = claimer;
		this.outbox = outbox;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	/**
	 * The transaction is started by hand, not with {@code @Transactional}, so that a failure at
	 * commit is also caught here and the Redis claim can be undone.
	 */
	public SeatHold hold(CurrentUser user, UUID eventId, UUID seatId) {
		UUID tenantId = user.tenantId();
		UUID buyerId = user.userId();

		switch (claimer.claim(tenantId, eventId, seatId, buyerId)) {
			case SEAT_NOT_FREE -> throw seatTaken();
			case ALREADY_HOLDING -> throw new ApiException(ErrorCode.HOLD_ALREADY_EXISTS);
			case CLAIMED -> {
				// Carry on and save the hold.
			}
		}

		try {
			return transaction.execute(status -> save(tenantId, eventId, seatId, buyerId, HOLD_TIME));
		}
		catch (EventNotOnSaleException e) {
			// The event was closed after the claim. Nothing is offered any more, so only the buyer is removed.
			claimer.forgetHolder(tenantId, eventId, buyerId);
			throw notOnSale();
		}
		catch (SeatTakenException | OptimisticLockingFailureException e) {
			// The database says someone else has the seat, so it must not go back to the free set.
			claimer.forgetHolder(tenantId, eventId, buyerId);
			throw seatTaken();
		}
		catch (RuntimeException e) {
			claimer.release(tenantId, eventId, seatId, buyerId);
			throw e;
		}
	}

	/**
	 * Holds a freed seat for a buyer who was promoted from the waitlist, for the given length of
	 * time. It is called inside a transaction that the caller already has open, so the hold is
	 * saved or lost together with the promotion. Redis is asked first, as in {@link #hold}.
	 *
	 * @return the hold, or empty if the buyer cannot have the seat: someone else took it, the
	 *         buyer already holds a seat of this event, or the event is no longer on sale
	 */
	public Optional<SeatHold> holdForPromotion(UUID tenantId, UUID eventId, UUID seatId, UUID buyerId,
			Duration length) {
		switch (claimer.claim(tenantId, eventId, seatId, buyerId)) {
			case SEAT_NOT_FREE, ALREADY_HOLDING -> {
				return Optional.empty();
			}
			case CLAIMED -> {
				// Carry on and save the hold.
			}
		}

		try {
			return Optional.of(save(tenantId, eventId, seatId, buyerId, length));
		}
		catch (EventNotOnSaleException | SeatTakenException e) {
			claimer.forgetHolder(tenantId, eventId, buyerId);
			return Optional.empty();
		}
		catch (RuntimeException e) {
			claimer.release(tenantId, eventId, seatId, buyerId);
			throw e;
		}
	}

	/** Runs inside the transaction: the seat, the hold and the HOLD_CREATED event are saved, or none of them. */
	private SeatHold save(UUID tenantId, UUID eventId, UUID seatId, UUID buyerId, Duration length) {
		Event event = eventRepository.findByIdAndTenantId(eventId, tenantId).orElseThrow();
		if (event.getStatus() != EventStatus.ON_SALE) {
			throw new EventNotOnSaleException();
		}
		Seat seat = seats.findByIdAndTenantIdAndEventId(seatId, tenantId, eventId).orElseThrow();
		if (seat.getStatus() != SeatStatus.AVAILABLE) {
			throw new SeatTakenException();
		}
		seat.hold();
		SeatHold hold = holds.save(new SeatHold(tenantId, seatId, buyerId, Instant.now().plus(length)));

		// Ids and a time only, no personal data. A relay sends it later.
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("hold_id", hold.getId());
		details.put("seat_id", seatId);
		details.put("event_id", eventId);
		details.put("buyer_id", buyerId);
		details.put("expires_at", hold.getExpiresAt());
		outbox.add(tenantId, OutboxEventTypes.HOLD_CREATED, hold.getId(), details);
		return hold;
	}

	private static ApiException seatTaken() {
		return new ApiException(ErrorCode.SEATS_SOLD_OUT, "This seat is not available");
	}

	private static ApiException notOnSale() {
		return new ApiException(ErrorCode.SEATS_SOLD_OUT, "This event is not on sale");
	}

	/** The event was closed while this hold was being saved. */
	private static final class EventNotOnSaleException extends RuntimeException {
	}

	/** Redis offered a seat that the database no longer has free. */
	private static final class SeatTakenException extends RuntimeException {
	}
}
