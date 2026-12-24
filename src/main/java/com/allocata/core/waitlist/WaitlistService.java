package com.allocata.core.waitlist;

import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;

/**
 * Lets a buyer wait in line for a sold out event. The line is first come, first served. Nobody is
 * promoted yet; that comes later.
 *
 * <p>The methods do not open a transaction of their own, so each repository call is a short
 * transaction. That lets the join recover when the database refuses a second entry for the same
 * buyer, which a single big transaction could not do.
 */
@Service
public class WaitlistService {

	private final EventRepository events;
	private final SeatRepository seats;
	private final WaitlistEntryRepository entries;
	private final SeatHoldRepository holds;

	public WaitlistService(EventRepository events, SeatRepository seats, WaitlistEntryRepository entries,
			SeatHoldRepository holds) {
		this.events = events;
		this.seats = seats;
		this.entries = entries;
		this.holds = holds;
	}

	/**
	 * Puts the buyer in the line of an event that is sold out. Asking again returns the same entry
	 * and the same place.
	 *
	 * @throws ApiException {@code NOT_FOUND} if the event is not in the buyer's tenant,
	 *         {@code INVALID_STATE_TRANSITION} if it is not on sale, {@code SEATS_AVAILABLE} if a seat is free
	 */
	public WaitlistJoin join(CurrentUser user, UUID eventId) {
		Event event = events.findByIdAndTenantId(eventId, user.tenantId())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Event not found"));
		if (event.getStatus() != EventStatus.ON_SALE) {
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "This event is not on sale");
		}

		Optional<WaitlistEntry> existing = entries.findByEventIdAndUserId(eventId, user.userId());
		if (existing.isPresent()) {
			return alreadyWaiting(existing.get());
		}
		if (seats.countByEventIdAndStatus(eventId, SeatStatus.AVAILABLE) > 0) {
			throw new ApiException(ErrorCode.SEATS_AVAILABLE);
		}

		try {
			WaitlistEntry entry = entries.saveAndFlush(new WaitlistEntry(user.tenantId(), eventId, user.userId()));
			return new WaitlistJoin(entry, positionOf(entry), true);
		}
		catch (DataIntegrityViolationException e) {
			// The same buyer joined at the same moment in another request. That entry is the one that counts.
			return alreadyWaiting(entries.findByEventIdAndUserId(eventId, user.userId()).orElseThrow());
		}
	}

	/**
	 * Where the buyer stands. A WAITING buyer gets their place in the line. A PROMOTED buyer has
	 * left the line and is told so, with the place 0 and the hold on the freed seat. An EXPIRED buyer
	 * missed the claim window and is told so. A cancelled buyer, or one who never joined,
	 * is not on the list. The answer is never a new entry.
	 *
	 * @throws ApiException {@code NOT_FOUND} if the event is not in the buyer's tenant or the buyer is not on the list
	 */
	public WaitlistPlace place(CurrentUser user, UUID eventId) {
		events.findByIdAndTenantId(eventId, user.tenantId())
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Event not found"));
		WaitlistEntry entry = entries.findByEventIdAndUserId(eventId, user.userId())
				.filter(found -> found.getStatus() != WaitlistStatus.CANCELLED)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "You are not on this waitlist"));
		if (entry.getStatus() == WaitlistStatus.WAITING) {
			return new WaitlistPlace(entry, positionOf(entry), null);
		}
		if (entry.getStatus() == WaitlistStatus.PROMOTED) {
			// A promoted buyer has the freed seat on hold. The hold is gone if it has already ended.
			SeatHold hold = holds.findActiveByBuyerAndEvent(user.tenantId(), eventId, user.userId()).stream()
					.findFirst().orElse(null);
			return new WaitlistPlace(entry, 0, hold);
		}
		// EXPIRED: the buyer did not take the seat in time. They are told so, with no place and no hold.
		return new WaitlistPlace(entry, 0, null);
	}

	private WaitlistJoin alreadyWaiting(WaitlistEntry entry) {
		// Only WAITING entries exist until promotion is built, so this is the whole story for now.
		if (entry.getStatus() != WaitlistStatus.WAITING) {
			throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, "You are no longer on this waitlist");
		}
		return new WaitlistJoin(entry, positionOf(entry), false);
	}

	/** 1 for the longest waiting buyer. */
	private long positionOf(WaitlistEntry entry) {
		return entries.countAhead(entry.getEventId(), entry.getCreatedAt(), entry.getId()) + 1;
	}
}
