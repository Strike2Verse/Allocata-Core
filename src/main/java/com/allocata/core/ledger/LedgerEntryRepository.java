package com.allocata.core.ledger;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * Extends the base Repository instead of JpaRepository on purpose, so no update
 * or delete method exists in Java. Only these methods are available.
 */
public interface LedgerEntryRepository extends Repository<LedgerEntry, UUID> {

	LedgerEntry save(LedgerEntry entry);

	List<LedgerEntry> saveAll(Iterable<LedgerEntry> entries);

	/** Saves the entries and sends them to the database at once, so a refusal shows up here. */
	List<LedgerEntry> saveAllAndFlush(Iterable<LedgerEntry> entries);

	/** Looks up by transaction only, so it can show another tenant's rows. Prefer the lookup with a tenant. */
	List<LedgerEntry> findByTransactionId(UUID transactionId);

	/** The rows of one transaction of one tenant. Another tenant's transaction gives an empty list. */
	List<LedgerEntry> findByTenantIdAndTransactionId(UUID tenantId, UUID transactionId);

	/** True if the transaction has already been reversed. */
	boolean existsByTenantIdAndReversesTransactionId(UUID tenantId, UUID reversesTransactionId);

	/**
	 * The sum of the signed amounts of one account of one tenant, or 0 if it has no entries. It is
	 * a {@code long} because the sum of many whole-cent amounts can be larger than an {@code int}.
	 */
	@Query("""
			select coalesce(sum(entry.amountCents), 0L) from LedgerEntry entry
			where entry.tenantId = :tenantId and entry.account = :account
			""")
	long sumOfAccount(@Param("tenantId") UUID tenantId, @Param("account") String account);

	/** The sum of every entry of one tenant, or 0 if it has none. In a sound ledger it is always 0. */
	@Query("""
			select coalesce(sum(entry.amountCents), 0L) from LedgerEntry entry
			where entry.tenantId = :tenantId
			""")
	long sumOfTenant(@Param("tenantId") UUID tenantId);
}
