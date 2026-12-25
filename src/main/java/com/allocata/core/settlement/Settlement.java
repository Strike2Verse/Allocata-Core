package com.allocata.core.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.hibernate.annotations.Immutable;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The settlement of one tenant's charges of one day. Maps to the settlements table. It is written
 * once and never changed, and there is at most one for each tenant and day.
 */
@Entity
@Immutable
@Table(name = "settlements")
public class Settlement {

	@Id
	@GeneratedValue
	private UUID id;

	@Column(nullable = false)
	private UUID tenantId;

	/** The day that was settled, in UTC. */
	@Column(nullable = false)
	private LocalDate day;

	@Column(nullable = false)
	private int chargeCount;

	/** The sum of the charges of the day, in cents. */
	@Column(nullable = false)
	private long grossCents;

	/** The rate that was used. */
	@Column(nullable = false)
	private int feePercent;

	@Column(nullable = false)
	private int feeCents;

	/** The ledger transaction of the fee. Empty when the fee is 0. */
	@Column
	private UUID ledgerTransactionId;

	@Column(nullable = false, updatable = false, columnDefinition = "timestamptz")
	private Instant createdAt;

	/** For JPA only. */
	protected Settlement() {
	}

	public Settlement(UUID tenantId, LocalDate day, int chargeCount, long grossCents, int feePercent, int feeCents,
			UUID ledgerTransactionId) {
		this.tenantId = tenantId;
		this.day = day;
		this.chargeCount = chargeCount;
		this.grossCents = grossCents;
		this.feePercent = feePercent;
		this.feeCents = feeCents;
		this.ledgerTransactionId = ledgerTransactionId;
		this.createdAt = Instant.now();
	}

	public UUID getId() {
		return id;
	}

	public UUID getTenantId() {
		return tenantId;
	}

	public LocalDate getDay() {
		return day;
	}

	public int getChargeCount() {
		return chargeCount;
	}

	public long getGrossCents() {
		return grossCents;
	}

	public int getFeePercent() {
		return feePercent;
	}

	public int getFeeCents() {
		return feeCents;
	}

	public UUID getLedgerTransactionId() {
		return ledgerTransactionId;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}
}
