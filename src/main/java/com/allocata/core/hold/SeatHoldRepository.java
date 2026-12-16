package com.allocata.core.hold;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SeatHoldRepository extends JpaRepository<SeatHold, UUID> {

	/** With ACTIVE there is at most one result, the database enforces it. */
	Optional<SeatHold> findBySeatIdAndStatus(UUID seatId, HoldStatus status);

	/** The buyers who have a hold in this status on any seat of one event. A hold knows only its seat. */
	@Query("""
			select hold.userId from SeatHold hold, Seat seat
			where seat.id = hold.seatId and seat.tenantId = :tenantId and seat.eventId = :eventId
			and hold.tenantId = :tenantId and hold.status = :status
			""")
	List<UUID> findUserIdsByEvent(@Param("tenantId") UUID tenantId, @Param("eventId") UUID eventId,
			@Param("status") HoldStatus status);

	/** For the expiry sweep: ACTIVE holds whose time has run out. */
	List<SeatHold> findByStatusAndExpiresAtBefore(HoldStatus status, Instant time);
}
