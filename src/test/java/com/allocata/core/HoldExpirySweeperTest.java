package com.allocata.core;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.allocata.core.hold.ExpiredHold;
import com.allocata.core.hold.HoldExpiryService;
import com.allocata.core.hold.HoldExpirySweeper;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatClaimer;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;

/** The sweep on its own, with stand-ins for the database and Redis. */
class HoldExpirySweeperTest {

	private final SeatHoldRepository holds = mock(SeatHoldRepository.class);
	private final HoldExpiryService expiry = mock(HoldExpiryService.class);
	private final SeatClaimer claimer = mock(SeatClaimer.class);
	private final HoldExpirySweeper sweeper = new HoldExpirySweeper(holds, expiry, claimer);

	@Test
	void oneFailureDoesNotStopTheRest() {
		SeatHold failing = holdWithId(UUID.randomUUID());
		SeatHold working = holdWithId(UUID.randomUUID());
		ExpiredHold expired = new ExpiredHold(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				UUID.randomUUID());
		when(holds.findByStatusAndExpiresAtBefore(eq(HoldStatus.ACTIVE), any(Instant.class)))
				.thenReturn(List.of(failing, working));
		when(expiry.expire(failing.getId())).thenThrow(new IllegalStateException("test failure"));
		when(expiry.expire(working.getId())).thenReturn(Optional.of(expired));

		sweeper.sweep();

		verify(claimer).release(expired.tenantId(), expired.eventId(), expired.seatId(), expired.buyerId());
		verifyNoMoreInteractions(claimer);
	}

	@Test
	void aFailedReleaseIsTriedAgainUntilItWorks() {
		ExpiredHold expired = oneExpiredHoldWhoseFirstReleaseFails();

		sweeper.sweep();
		sweeper.sweep();
		sweeper.sweep();

		// The failed call and one retry, then nothing more.
		verify(claimer, times(2)).release(expired.tenantId(), expired.eventId(), expired.seatId(), expired.buyerId());
	}

	@Test
	void aRetryIsDroppedWhenTheBuyerHoldsAgain() {
		ExpiredHold expired = oneExpiredHoldWhoseFirstReleaseFails();
		when(holds.findUserIdsByEvent(expired.tenantId(), expired.eventId(), HoldStatus.ACTIVE))
				.thenReturn(List.of(expired.buyerId()));

		sweeper.sweep();
		sweeper.sweep();

		verify(claimer).release(expired.tenantId(), expired.eventId(), expired.seatId(), expired.buyerId());
	}

	// Helpers

	/** One overdue hold on the first sweep only, and Redis failing the first release of it. */
	private ExpiredHold oneExpiredHoldWhoseFirstReleaseFails() {
		SeatHold hold = holdWithId(UUID.randomUUID());
		ExpiredHold expired = new ExpiredHold(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				UUID.randomUUID());
		when(holds.findByStatusAndExpiresAtBefore(eq(HoldStatus.ACTIVE), any(Instant.class)))
				.thenReturn(List.of(hold), List.of());
		when(expiry.expire(hold.getId())).thenReturn(Optional.of(expired));
		doThrow(new IllegalStateException("test failure")).doReturn(true).when(claimer)
				.release(expired.tenantId(), expired.eventId(), expired.seatId(), expired.buyerId());
		return expired;
	}

	private static SeatHold holdWithId(UUID id) {
		SeatHold hold = mock(SeatHold.class);
		when(hold.getId()).thenReturn(id);
		return hold;
	}
}
