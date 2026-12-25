package com.allocata.core.charge;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ChargeRepository extends JpaRepository<Charge, UUID> {

	/** An order is paid at most once, so there is at most one charge. */
	Optional<Charge> findByOrderId(UUID orderId);

	/** The charge made with a key. A key belongs to one buyer of one tenant, so there is at most one. */
	Optional<Charge> findByTenantIdAndUserIdAndIdempotencyKey(UUID tenantId, UUID userId, String idempotencyKey);

	/**
	 * The charges of one tenant made from {@code from} (included) up to {@code until} (not included),
	 * counted and added up by the database. With no charge the count and the sum are 0.
	 */
	@Query("""
			select new com.allocata.core.charge.ChargeTotals(count(charge), coalesce(sum(charge.amountCents), 0L))
			from Charge charge
			where charge.tenantId = :tenantId and charge.createdAt >= :from and charge.createdAt < :until
			""")
	ChargeTotals totalsBetween(@Param("tenantId") UUID tenantId, @Param("from") Instant from,
			@Param("until") Instant until);
}
