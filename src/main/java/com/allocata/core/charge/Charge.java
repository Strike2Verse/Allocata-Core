package com.allocata.core.charge;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.Immutable;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The payment of one order. Maps to the charges table. It is written once and never changed, and
 * it holds the Idempotency-Key of the request that made it.
 */
@Entity
@Immutable
@Table(name = "charges")
public class Charge {

	@Id
	@GeneratedValue
	private UUID id;

	@Column(nullable = false)
	private UUID tenantId;

	/** The buyer who paid. */
	@Column(nullable = false)
	private UUID userId;

	/** An order is paid at most once (unique in the database). */
	@Column(nullable = false, unique = true)
	private UUID orderId;

	/** Whole cents, the price of the order. */
	@Column(nullable = false)
	private int amountCents;

	/** The ledger transaction that recorded the money. Empty for a free order. */
	@Column
	private UUID ledgerTransactionId;

	@Column(nullable = false, columnDefinition = "text")
	private String idempotencyKey;

	@Column(nullable = false, updatable = false, columnDefinition = "timestamptz")
	private Instant createdAt;

	/** For JPA only. */
	protected Charge() {
	}

	public Charge(UUID tenantId, UUID userId, UUID orderId, int amountCents, UUID ledgerTransactionId,
			String idempotencyKey) {
		this.tenantId = tenantId;
		this.userId = userId;
		this.orderId = orderId;
		this.amountCents = amountCents;
		this.ledgerTransactionId = ledgerTransactionId;
		this.idempotencyKey = idempotencyKey;
		this.createdAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public UUID getTenantId() {
		return tenantId;
	}

	public UUID getUserId() {
		return userId;
	}

	public UUID getOrderId() {
		return orderId;
	}

	public int getAmountCents() {
		return amountCents;
	}

	public UUID getLedgerTransactionId() {
		return ledgerTransactionId;
	}

	public String getIdempotencyKey() {
		return idempotencyKey;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}
}
