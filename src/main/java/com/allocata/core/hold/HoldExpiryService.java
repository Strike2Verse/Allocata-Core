package com.allocata.core.hold;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Ends holds whose time has run out. Only the database is changed here, not Redis. */
@Service
public class HoldExpiryService {

	private final SeatHoldRepository holds;
	private final HoldEnding ending;

	public HoldExpiryService(SeatHoldRepository holds, HoldEnding ending) {
		this.holds = holds;
		this.ending = ending;
	}

	/**
	 * Marks one hold EXPIRED, cancels its PENDING order and marks its seat AVAILABLE, all or none.
	 * If two callers try at once, the seat version lets only one of them save.
	 *
	 * @return the expired hold, or empty if there was nothing to do: unknown, already ended or
	 *         not due yet
	 */
	@Transactional
	public Optional<EndedHold> expire(UUID holdId) {
		SeatHold hold = holds.findById(holdId).orElse(null);
		if (hold == null || hold.getStatus() != HoldStatus.ACTIVE || hold.getExpiresAt().isAfter(Instant.now())) {
			return Optional.empty();
		}

		hold.expire();
		return Optional.of(ending.finish(hold));
	}
}
