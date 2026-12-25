package com.allocata.core.charge;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ChargeRepository extends JpaRepository<Charge, UUID> {

	/** An order is paid at most once, so there is at most one charge. */
	Optional<Charge> findByOrderId(UUID orderId);

	/** The charge made with a key. A key belongs to one buyer of one tenant, so there is at most one. */
	Optional<Charge> findByTenantIdAndUserIdAndIdempotencyKey(UUID tenantId, UUID userId, String idempotencyKey);
}
