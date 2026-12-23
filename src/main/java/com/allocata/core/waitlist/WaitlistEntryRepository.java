package com.allocata.core.waitlist;

import java.util.Optional;
import java.time.Instant;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WaitlistEntryRepository extends JpaRepository<WaitlistEntry, UUID> {

	boolean existsByEventIdAndUserId(UUID eventId, UUID userId);

	Optional<WaitlistEntry> findByEventIdAndUserId(UUID eventId, UUID userId);

	/**
	 * How many people who are still WAITING joined before the given entry. Two joins at the same
	 * moment are ordered by id, so every entry has its own place.
	 */
	@Query("""
			select count(w) from WaitlistEntry w
			where w.eventId = :eventId and w.status = com.allocata.core.waitlist.WaitlistStatus.WAITING
			  and (w.createdAt < :createdAt or (w.createdAt = :createdAt and w.id < :id))
			""")
	long countAhead(@Param("eventId") UUID eventId, @Param("createdAt") Instant createdAt, @Param("id") UUID id);

	/** The longest-waiting entry with the given status, for promotion. */
	Optional<WaitlistEntry> findFirstByEventIdAndStatusOrderByCreatedAt(UUID eventId, WaitlistStatus status);

	/**
	 * Takes the entry that has waited longest and locks it, in the same order as the places are
	 * counted. A row that another transaction has locked is skipped, so two promotions at the same
	 * moment never take the same buyer. Must run inside a transaction.
	 */
	@Query(value = """
			SELECT * FROM waitlist_entries
			WHERE tenant_id = :tenantId AND event_id = :eventId AND status = 'WAITING'
			ORDER BY created_at, id
			LIMIT 1
			FOR UPDATE SKIP LOCKED
			""", nativeQuery = true)
	Optional<WaitlistEntry> claimOldestWaiting(@Param("tenantId") UUID tenantId, @Param("eventId") UUID eventId);
}
