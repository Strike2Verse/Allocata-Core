package com.allocata.core.charge;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ChargeRepository extends JpaRepository<Charge, UUID> {

	/** An order is paid at most once, so there is at most one charge. */
	Optional<Charge> findByOrderId(UUID orderId);
}
