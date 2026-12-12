package com.allocata.core.event;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface EventRepository extends JpaRepository<Event, UUID> {

	/** Includes the tenant so one organizer cannot load another organizer's event by id. */
	Optional<Event> findByIdAndTenantId(UUID id, UUID tenantId);

	/** Every event of one organizer, for admins. */
	List<Event> findByTenantIdOrderByStartsAt(UUID tenantId);

	/** One organizer's events without one status, used to hide drafts from buyers. */
	List<Event> findByTenantIdAndStatusNotOrderByStartsAt(UUID tenantId, EventStatus status);
}
