package com.allocata.core.hold;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.allocata.core.logging.LogContext;

/**
 * Every few seconds, ends the holds whose time has run out and offers their seats again. Each
 * hold is saved in PostgreSQL first and only then given back in Redis.
 *
 * <p>A release that Redis fails to take is tried again on the next run. The list is kept in
 * memory: after a restart {@link FreeSeatLoader} rebuilds Redis from the database anyway.
 */
@Component
public class HoldExpirySweeper {

	private static final Logger log = LoggerFactory.getLogger(HoldExpirySweeper.class);

	private final SeatHoldRepository holds;
	private final HoldExpiryService expiry;
	private final SeatClaimer claimer;

	/** Releases that failed. Only the sweep uses it, and runs never overlap. */
	private final List<EndedHold> toRetry = new ArrayList<>();

	public HoldExpirySweeper(SeatHoldRepository holds, HoldExpiryService expiry, SeatClaimer claimer) {
		this.holds = holds;
		this.expiry = expiry;
		this.claimer = claimer;
	}

	/** The wait is counted from the end of one run to the start of the next, so runs never overlap. */
	@Scheduled(fixedDelayString = "${allocata.holds.sweep-delay:5s}",
			initialDelayString = "${allocata.holds.sweep-delay:5s}")
	public void sweep() {
		// Every log line of this run shows the same run id, and so does an event written to the outbox by it.
		try (LogContext.Run ignored = LogContext.startRun("hold-sweep")) {
			retryFailedReleases();
			List<SeatHold> overdue = holds.findByStatusAndExpiresAtBefore(HoldStatus.ACTIVE, Instant.now());
			for (SeatHold hold : overdue) {
				expireAndRelease(hold.getId());
			}
		}
	}

	private void retryFailedReleases() {
		List<EndedHold> failed = List.copyOf(toRetry);
		toRetry.clear();
		for (EndedHold expired : failed) {
			release(expired, true);
		}
	}

	/** A failure is logged and does not stop the other holds. */
	private void expireAndRelease(UUID holdId) {
		try {
			expiry.expire(holdId).ifPresent(expired -> release(expired, false));
		}
		catch (RuntimeException e) {
			log.warn("Could not expire hold {}", holdId, e);
		}
	}

	/**
	 * Gives the seat back in Redis, or keeps it for the next run. A retry is dropped if the buyer
	 * has a new hold on this event: they could only get one if the first release did reach Redis,
	 * and releasing again would let them hold two seats.
	 */
	private void release(EndedHold expired, boolean retry) {
		try {
			if (retry && holds.findUserIdsByEvent(expired.tenantId(), expired.eventId(), HoldStatus.ACTIVE)
					.contains(expired.buyerId())) {
				return;
			}
			claimer.release(expired.tenantId(), expired.eventId(), expired.seatId(), expired.buyerId());
		}
		catch (RuntimeException e) {
			toRetry.add(expired);
			log.warn("Could not give seat {} back in Redis, will try again", expired.seatId(), e);
		}
	}
}
