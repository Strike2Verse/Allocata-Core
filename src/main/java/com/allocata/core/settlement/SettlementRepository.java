package com.allocata.core.settlement;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface SettlementRepository extends JpaRepository<Settlement, UUID> {

	/** A day of a tenant is settled at most once, so there is at most one. */
	Optional<Settlement> findByTenantIdAndDay(UUID tenantId, LocalDate day);
}
