package com.allocata.core.waitlist;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;

/**
 * Moves the buyer who has waited longest out of the line. The seat is not kept for them yet; that
 * is a later step. The promotion and its outbox event are saved in one transaction, so both
 * happen or neither does.
 */
@Service
public class WaitlistPromotionService {

	private final WaitlistEntryRepository entries;
	private final OutboxWriter outbox;

	public WaitlistPromotionService(WaitlistEntryRepository entries, OutboxWriter outbox) {
		this.entries = entries;
		this.outbox = outbox;
	}

	/**
	 * Promotes the first WAITING buyer of the event. Two calls at the same moment promote two
	 * different buyers, because a locked entry is skipped.
	 *
	 * @return the promoted entry, or empty if nobody is waiting
	 */
	@Transactional
	public Optional<WaitlistEntry> promoteNext(UUID tenantId, UUID eventId) {
		Optional<WaitlistEntry> next = entries.claimOldestWaiting(tenantId, eventId);
		next.ifPresent(entry -> {
			entry.promote();
			// Ids only, no personal data. A relay sends the event later.
			Map<String, Object> details = new LinkedHashMap<>();
			details.put("entry_id", entry.getId());
			details.put("event_id", entry.getEventId());
			details.put("buyer_id", entry.getUserId());
			outbox.add(entry.getTenantId(), OutboxEventTypes.WAITLIST_PROMOTED, entry.getId(), details);
		});
		return next;
	}
}
