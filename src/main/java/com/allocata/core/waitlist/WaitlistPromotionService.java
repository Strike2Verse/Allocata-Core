package com.allocata.core.waitlist;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;

/**
 * Moves the buyer who has waited longest out of the line and holds the freed seat for them for
 * the claim window. The promotion, the hold and their outbox events are saved in one transaction,
 * so all of it happens or none of it does.
 *
 * <p>If nobody can take the seat for them, for example because a fresh buyer was quicker, nobody
 * is promoted and the line stays as it is.
 */
@Service
public class WaitlistPromotionService {

	private final WaitlistEntryRepository entries;
	private final OutboxWriter outbox;
	private final HoldService holds;
	private final SeatHoldRepository holdRows;
	private final Duration claimWindow;

	public WaitlistPromotionService(WaitlistEntryRepository entries, OutboxWriter outbox, HoldService holds,
			SeatHoldRepository holdRows, @Value("${allocata.waitlist.claim-window:48h}") Duration claimWindow) {
		this.entries = entries;
		this.outbox = outbox;
		this.holds = holds;
		this.holdRows = holdRows;
		this.claimWindow = claimWindow;
	}

	/**
	 * Promotes the first WAITING buyer of the event and holds the freed seat for them. Two calls at
	 * the same moment take two different buyers, because a locked entry is skipped.
	 *
	 * @param seatId the seat that was freed
	 * @return the promoted entry, or empty if nobody is waiting or the seat could not be held
	 */
	@Transactional
	public Optional<WaitlistEntry> promoteNext(UUID tenantId, UUID eventId, UUID seatId) {
		Optional<WaitlistEntry> next = entries.claimOldestWaiting(tenantId, eventId);
		if (next.isEmpty()) {
			return Optional.empty();
		}
		WaitlistEntry entry = next.get();
		Optional<SeatHold> hold = holds.holdForPromotion(tenantId, eventId, seatId, entry.getUserId(), claimWindow);
		if (hold.isEmpty()) {
			return Optional.empty();
		}

		entry.promote();
		// Ids and a time only, no personal data. A relay sends the event later.
		Map<String, Object> details = new LinkedHashMap<>();
		details.put("entry_id", entry.getId());
		details.put("event_id", entry.getEventId());
		details.put("buyer_id", entry.getUserId());
		details.put("seat_id", seatId);
		details.put("hold_id", hold.get().getId());
		details.put("expires_at", hold.get().getExpiresAt());
		outbox.add(entry.getTenantId(), OutboxEventTypes.WAITLIST_PROMOTED, entry.getId(), details);
		return Optional.of(entry);
	}

	/**
	 * A hold of this buyer has ended. If the buyer was promoted and holds no seat of the event any
	 * more, the claim window is over for them: the entry becomes EXPIRED. A buyer who still holds a
	 * seat of the event is left alone, because the hold that ended was an older one.
	 *
	 * @return true if an entry was expired
	 */
	@Transactional
	public boolean expirePromotion(UUID tenantId, UUID eventId, UUID buyerId) {
		Optional<WaitlistEntry> promoted = entries.findByEventIdAndUserId(eventId, buyerId)
				.filter(entry -> entry.getTenantId().equals(tenantId) && entry.getStatus() == WaitlistStatus.PROMOTED);
		if (promoted.isEmpty() || !holdRows.findActiveByBuyerAndEvent(tenantId, eventId, buyerId).isEmpty()) {
			return false;
		}
		promoted.get().expire();
		return true;
	}
}
