package com.allocata.core.hold;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.security.CurrentUser;

/**
 * Lets a buyer give up a hold. PostgreSQL is changed first, then the seat is offered again in
 * Redis, the same way as when a hold expires.
 */
@Service
public class HoldReleaseService {

	private static final Logger log = LoggerFactory.getLogger(HoldReleaseService.class);

	private final SeatHoldRepository holds;
	private final HoldEnding ending;
	private final SeatClaimer claimer;
	private final TransactionTemplate transaction;

	public HoldReleaseService(SeatHoldRepository holds, HoldEnding ending, SeatClaimer claimer,
			PlatformTransactionManager transactionManager) {
		this.holds = holds;
		this.ending = ending;
		this.claimer = claimer;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	/**
	 * Releasing a hold that is already released changes nothing. An overdue hold that the sweep has
	 * not reached yet can still be released.
	 */
	public SeatHold release(CurrentUser user, UUID holdId) {
		// Someone else's hold, or one in another tenant, is NOT_FOUND, so it does not reveal that it exists.
		SeatHold found = holds.findById(holdId)
				.filter(hold -> hold.getTenantId().equals(user.tenantId()) && hold.getUserId().equals(user.userId()))
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Hold not found"));

		Optional<EndedHold> ended = transaction.execute(status -> endIfActive(holdId));
		ended.ifPresent(this::offerAgain);
		return holds.findById(found.getId()).orElseThrow();
	}

	/** Runs inside the transaction: the hold, its order and its seat change together, or not at all. */
	private Optional<EndedHold> endIfActive(UUID holdId) {
		// The row is locked first, so a payment that is saving the same hold finishes before this reads it.
		SeatHold hold = holds.findByIdForUpdate(holdId).orElseThrow();
		switch (hold.getStatus()) {
			case RELEASED -> {
				return Optional.empty();
			}
			case EXPIRED -> throw new ApiException(ErrorCode.HOLD_EXPIRED);
			case CONVERTED -> throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION,
					"This hold was already turned into a purchase");
			case ACTIVE -> {
				hold.release();
				return Optional.of(ending.finish(hold));
			}
		}
		throw new IllegalStateException("Unknown hold status " + hold.getStatus());
	}

	/** The hold is already released, so a failure here is logged, not returned. Publishing the event again offers the seat. */
	private void offerAgain(EndedHold ended) {
		try {
			claimer.release(ended.tenantId(), ended.eventId(), ended.seatId(), ended.buyerId());
		}
		catch (RuntimeException e) {
			log.warn("Could not give seat {} back in Redis after a release", ended.seatId(), e);
		}
	}
}
