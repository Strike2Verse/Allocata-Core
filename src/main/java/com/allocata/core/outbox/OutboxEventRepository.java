package com.allocata.core.outbox;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

	/** Oldest events first, without locking. */
	List<OutboxEvent> findTop100ByStatusOrderByCreatedAt(OutboxStatus status);

	/**
	 * Takes up to {@code limit} of the oldest PENDING events that are due at {@code now}, and locks
	 * them until the surrounding transaction ends. A row that another transaction has already locked
	 * is skipped, not waited for, so two relays never take the same event.
	 * Must be called inside a transaction, or the lock is released at once.
	 */
	@Query(value = """
			SELECT * FROM outbox_events
			WHERE status = 'PENDING' AND next_attempt_at <= CAST(:now AS timestamptz)
			ORDER BY created_at
			LIMIT :limit
			FOR UPDATE SKIP LOCKED
			""", nativeQuery = true)
	List<OutboxEvent> claimPending(@Param("limit") int limit, @Param("now") Instant now);
}
