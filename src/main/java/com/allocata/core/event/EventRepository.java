package com.allocata.core.event;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EventRepository extends JpaRepository<Event, UUID> {

	/** Includes the tenant so one organizer cannot load another organizer's event by id. */
	Optional<Event> findByIdAndTenantId(UUID id, UUID tenantId);

	/** Events of every organizer in one status, for the app itself, never for a request. */
	List<Event> findByStatus(EventStatus status);

	/** Every event of one organizer, for admins. */
	Page<Event> findByTenantId(UUID tenantId, Pageable pageable);

	/** One organizer's events without one status, used to hide drafts from buyers. */
	Page<Event> findByTenantIdAndStatusNot(UUID tenantId, EventStatus status, Pageable pageable);
}
