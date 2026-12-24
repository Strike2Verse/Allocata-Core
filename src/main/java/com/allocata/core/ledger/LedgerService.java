package com.allocata.core.ledger;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes to the double-entry ledger. Every posting is a debit and a credit of the same amount that
 * are saved together, so they add up to zero.
 *
 * <p>The database checks that a transaction adds up to zero when it commits. That is why both rows
 * of a pair must be saved in one database transaction, and why this class does it in one method.
 */
@Service
public class LedgerService {

	private final LedgerEntryRepository entries;

	public LedgerService(LedgerEntryRepository entries) {
		this.entries = entries;
	}

	/**
	 * Posts one payment: a debit on one account and a credit on another, of the same amount.
	 * Nothing is written if the input is wrong.
	 *
	 * @param amountCents whole cents, greater than zero
	 * @return the id that groups the two rows of this posting
	 * @throws IllegalArgumentException if the amount is zero or negative, or both accounts are the same
	 */
	@Transactional
	public UUID post(UUID tenantId, LedgerAccount debit, LedgerAccount credit, int amountCents) {
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(debit, "debit");
		Objects.requireNonNull(credit, "credit");
		if (amountCents <= 0) {
			throw new IllegalArgumentException("A ledger amount must be greater than zero, not " + amountCents);
		}
		if (debit == credit) {
			throw new IllegalArgumentException("A posting needs two different accounts, not " + debit + " twice");
		}

		UUID transactionId = UUID.randomUUID();
		entries.saveAll(List.of(new LedgerEntry(tenantId, transactionId, debit.name(), amountCents),
				new LedgerEntry(tenantId, transactionId, credit.name(), -amountCents)));
		return transactionId;
	}
}
