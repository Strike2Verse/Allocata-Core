package com.allocata.core.sale;

import java.util.List;
import java.util.UUID;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventResponse;
import com.allocata.core.event.EventService;
import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.FreeSeats;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;

/** Puts an event on sale and closes it: PostgreSQL is changed first, then Redis. */
@Service
public class EventSaleService {

	private final EventRepository events;
	private final EventService eventService;
	private final SeatRepository seats;
	private final FreeSeats freeSeats;

	public EventSaleService(EventRepository events, EventService eventService, SeatRepository seats,
			FreeSeats freeSeats) {
		this.events = events;
		this.eventService = eventService;
		this.seats = seats;
		this.freeSeats = freeSeats;
	}

	/**
	 * Publishing an event that is already on sale offers its free seats again, so a failure in
	 * Redis is fixed by asking again.
	 */
	public EventResponse publish(CurrentUser user, UUID eventId) {
		Event event = events.findByIdAndTenantId(eventId, user.tenantId())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Event not found"));
		if (event.getStatus() == EventStatus.CLOSED) {
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "A closed event cannot be put on sale");
		}

		List<UUID> freeSeatIds = seats
				.findByTenantIdAndEventIdAndStatus(user.tenantId(), eventId, SeatStatus.AVAILABLE)
				.stream()
				.map(Seat::getId)
				.toList();

		if (event.getStatus() == EventStatus.DRAFT) {
			// Every seat of a draft is free, so no free seat means no seat at all.
			if (freeSeatIds.isEmpty()) {
				throw new ApiException(ErrorCode.VALIDATION_FAILED, "An event needs at least one seat to go on sale");
			}
			event.putOnSale();
			save(event);
		}

		freeSeats.offer(user.tenantId(), eventId, freeSeatIds);
		return eventService.get(user, eventId);
	}

	/**
	 * Closing an event that is already closed removes its Redis sets again, so a failure in Redis
	 * is fixed by asking again. Holds that already exist stay and expire as usual.
	 */
	public EventResponse close(CurrentUser user, UUID eventId) {
		Event event = events.findByIdAndTenantId(eventId, user.tenantId())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Event not found"));
		if (event.getStatus() == EventStatus.DRAFT) {
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "A draft event cannot be closed");
		}

		if (event.getStatus() == EventStatus.ON_SALE) {
			event.close();
			save(event);
		}

		freeSeats.withdraw(user.tenantId(), eventId);
		return eventService.get(user, eventId);
	}

	private void save(Event event) {
		try {
			events.save(event);
		}
		catch (OptimisticLockingFailureException e) {
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
					"The event was changed at the same moment, try again");
		}
	}
}
