package com.allocata.core.seat;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SeatRepository extends JpaRepository<Seat, UUID> {

	List<Seat> findByEventIdOrderByLabel(UUID eventId);

	/** The same list limited to one tenant, for requests from the API. */
	Page<Seat> findByTenantIdAndEventId(UUID tenantId, UUID eventId, Pageable pageable);

	List<Seat> findByTenantIdAndEventIdAndStatus(UUID tenantId, UUID eventId, SeatStatus status);

	/** One seat, only if it belongs to this tenant and event. */
	Optional<Seat> findByIdAndTenantIdAndEventId(UUID id, UUID tenantId, UUID eventId);

	boolean existsByEventIdAndLabel(UUID eventId, String label);

	/** For example the number of AVAILABLE seats, used to seed stock in Redis. */
	long countByEventIdAndStatus(UUID eventId, SeatStatus status);

	/** The AVAILABLE seats of all of one tenant's events that are on sale. */
	@Query("""
			select count(seat) from Seat seat, Event event
			where event.id = seat.eventId and seat.tenantId = :tenantId and event.tenantId = :tenantId
			and seat.status = com.allocata.core.seat.SeatStatus.AVAILABLE
			and event.status = com.allocata.core.event.EventStatus.ON_SALE
			""")
	long countFreeSeatsOnSale(@Param("tenantId") UUID tenantId);
}
