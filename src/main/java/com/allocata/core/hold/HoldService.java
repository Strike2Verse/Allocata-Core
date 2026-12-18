package com.allocata.core.hold;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventResponse;
import com.allocata.core.event.EventService;
import com.allocata.core.event.EventStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;

/**
 * Holds a seat for a buyer. Redis decides who gets the seat, then PostgreSQL saves the hold as
 * the durable record. If saving fails, the claim in Redis is undone.
 */
@Service
public class HoldService {

	private static final Duration HOLD_TIME = Duration.ofMinutes(10);

	private final EventService events;
	private final EventRepository eventRepository;
	private final SeatRepository seats;
	private final SeatHoldRepository holds;
	private final SeatClaimer claimer;
	private final TransactionTemplate transaction;

	public HoldService(EventService events, EventRepository eventRepository, SeatRepository seats, SeatHoldRepository holds, SeatClaimer claimer,
			PlatformTransactionManager transactionManager) {
		this.events = events;
		this.eventRepository = eventRepository;
		this.seats = seats;
		this.holds = holds;
		this.claimer = claimer;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	/**
	 * The transaction is started by hand, not with {@code @Transactional}, so that a failure at
	 * commit is also caught here and the Redis claim can be undone.
	 */
	public SeatHold hold(CurrentUser user, UUID eventId, UUID seatId) {
		UUID tenantId = user.tenantId();
		UUID buyerId = user.userId();

		// NOT_FOUND for a draft or another tenant's event, or a seat that is not part of it.
		EventResponse event = events.get(user, eventId);
		if (event.status() != EventStatus.ON_SALE) {
			throw notOnSale();
		}
		if (seats.findByIdAndTenantIdAndEventId(seatId, tenantId, eventId).isEmpty()) {
			throw new ApiException(ErrorCode.NOT_FOUND, "Seat not found");
		}

		switch (claimer.claim(tenantId, eventId, seatId, buyerId)) {
			case SEAT_NOT_FREE -> throw seatTaken();
			case ALREADY_HOLDING -> throw new ApiException(ErrorCode.HOLD_ALREADY_EXISTS);
			case CLAIMED -> {
				// Carry on and save the hold.
			}
		}

		try {
			return transaction.execute(status -> save(tenantId, eventId, seatId, buyerId));
		}
		catch (EventNotOnSaleException e) {
			// The event was closed after the first check. Nothing is offered any more, so only the buyer is removed.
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

	/** Runs inside the transaction: both changes are saved, or neither. */
	private SeatHold save(UUID tenantId, UUID eventId, UUID seatId, UUID buyerId) {
		Event event = eventRepository.findByIdAndTenantId(eventId, tenantId).orElseThrow();
		if (event.getStatus() != EventStatus.ON_SALE) {
			throw new EventNotOnSaleException();
		}
		Seat seat = seats.findByIdAndTenantIdAndEventId(seatId, tenantId, eventId).orElseThrow();
		if (seat.getStatus() != SeatStatus.AVAILABLE) {
			throw new SeatTakenException();
		}
		seat.hold();
		return holds.save(new SeatHold(tenantId, seatId, buyerId, Instant.now().plus(HOLD_TIME)));
	}

	private static ApiException seatTaken() {
		return new ApiException(ErrorCode.SEATS_SOLD_OUT, "This seat is already taken");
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
