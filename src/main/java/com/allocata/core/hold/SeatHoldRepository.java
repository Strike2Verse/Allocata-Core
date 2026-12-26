package com.allocata.core.hold;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

public interface SeatHoldRepository extends JpaRepository<SeatHold, UUID> {

	/** For example the number of ACTIVE holds of one tenant. */
	long countByTenantIdAndStatus(UUID tenantId, HoldStatus status);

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

	/** Like {@link #findUserIdsByEvent}, for holds in any of the given statuses. */
	@Query("""
			select hold.userId from SeatHold hold, Seat seat
			where seat.id = hold.seatId and seat.tenantId = :tenantId and seat.eventId = :eventId
			and hold.tenantId = :tenantId and hold.status in :statuses
			""")
	List<UUID> findUserIdsByEventAndStatusIn(@Param("tenantId") UUID tenantId, @Param("eventId") UUID eventId,
			@Param("statuses") Collection<HoldStatus> statuses);

	/** For the expiry sweep: ACTIVE holds whose time has run out. */
	List<SeatHold> findByStatusAndExpiresAtBefore(HoldStatus status, Instant time);

	/**
	 * The ACTIVE holds a buyer has on any seat of one event, the latest first. The buyer holds one
	 * seat per event, so this has at most one entry.
	 */
	@Query("""
			select hold from SeatHold hold, Seat seat
			where seat.id = hold.seatId and seat.tenantId = :tenantId and seat.eventId = :eventId
			and hold.tenantId = :tenantId and hold.userId = :userId and hold.status = com.allocata.core.hold.HoldStatus.ACTIVE
			order by hold.expiresAt desc
			""")
	List<SeatHold> findActiveByBuyerAndEvent(@Param("tenantId") UUID tenantId, @Param("eventId") UUID eventId,
			@Param("userId") UUID userId);

	/**
	 * Reads a hold and locks its row until the transaction ends, so another transaction that wants
	 * to change the same hold waits. It also reads the newest status, after any wait.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select hold from SeatHold hold where hold.id = :id")
	Optional<SeatHold> findByIdForUpdate(@Param("id") UUID id);
}
