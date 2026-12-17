package com.allocata.core.seat;

import java.util.List;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.api.PageResponse;
import com.allocata.core.event.EventResponse;
import com.allocata.core.event.EventService;
import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.FreeSeats;
import com.allocata.core.security.CurrentUser;

/**
 * Adding and listing the seats of an event. Both first load the event through
 * {@link EventService}, so the tenant and DRAFT rules are written in one place only.
 */
@Service
public class SeatService {

	private final SeatRepository seats;
	private final EventService events;

	private final FreeSeats freeSeats;

	public SeatService(SeatRepository seats, EventService events, FreeSeats freeSeats) {
		this.seats = seats;
		this.events = events;
		this.freeSeats = freeSeats;
	}

	public SeatResponse create(CurrentUser user, UUID eventId, CreateSeatRequest request) {
		EventResponse event = events.get(user, eventId);
		Seat seat = new Seat(user.tenantId(), eventId, request.label(), request.priceCents());
		Seat saved;
		try {
			saved = seats.saveAndFlush(seat);
		}
		catch (DataIntegrityViolationException e) {
			// The database guarantees one label per event, even when two requests arrive together.
			if (seats.existsByEventIdAndLabel(eventId, request.label())) {
				throw new ApiException(ErrorCode.VALIDATION_FAILED, "This event already has a seat with that label");
			}
			throw e;
		}
		// A draft's seats are offered when it is published.
		if (event.status() == EventStatus.ON_SALE) {
			freeSeats.offer(user.tenantId(), eventId, List.of(saved.getId()));
		}
		return SeatResponse.from(saved);
	}

	public PageResponse<SeatResponse> list(CurrentUser user, UUID eventId, Pageable pageable) {
		events.get(user, eventId);
		return PageResponse.from(seats.findByTenantIdAndEventId(user.tenantId(), eventId, pageable),
				SeatResponse::from);
	}
}
