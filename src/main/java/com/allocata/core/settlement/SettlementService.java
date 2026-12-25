package com.allocata.core.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.allocata.core.charge.ChargeRepository;
import com.allocata.core.charge.ChargeTotals;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;

/**
 * Settles the charges of one tenant for one day: it adds them up, works out the platform fee and
 * posts it to the ledger, and saves a settlement row. The posting and the row are saved in one
 * database transaction, so the fee is posted if and only if the day is marked as settled.
 *
 * <p>A day runs from 00:00 UTC to 00:00 UTC of the next day. The fee is a debit on
 * {@code TICKET_REVENUE} (what is left for the organizer shrinks) and a credit on
 * {@code PLATFORM_FEE}, so the ledger still adds up to 0.
 */
@Service
public class SettlementService {

	private final ChargeRepository charges;
	private final SettlementRepository settlements;
	private final LedgerService ledger;

	public SettlementService(ChargeRepository charges, SettlementRepository settlements, LedgerService ledger) {
		this.charges = charges;
		this.settlements = settlements;
		this.ledger = ledger;
	}

	/**
	 * Settles one day of one tenant. The fee is the sum of the charges times the percent, rounded down.
	 * A fee of 0 makes a settlement row and no posting, because the ledger refuses an amount of 0.
	 *
	 * @param feePercent the platform's share, from 0 to 100
	 * @return the settlement, or empty if the tenant had no charges that day (nothing is saved)
	 * @throws IllegalArgumentException if the day is not over yet (a charge could still come in), or the
	 *         percent is not from 0 to 100; these are mistakes of the caller and nothing is written
	 */
	@Transactional
	public Optional<Settlement> settle(UUID tenantId, LocalDate day, int feePercent) {
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(day, "day");
		if (feePercent < 0 || feePercent > 100) {
			throw new IllegalArgumentException("The fee percent must be from 0 to 100");
		}
		// Today is not over, so a charge made later today would be missed for good.
		if (!day.isBefore(LocalDate.now(ZoneOffset.UTC))) {
			throw new IllegalArgumentException("Only a day that is over can be settled");
		}

		Instant from = day.atStartOfDay(ZoneOffset.UTC).toInstant();
		Instant until = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
		ChargeTotals totals = charges.totalsBetween(tenantId, from, until);
		if (totals.count() == 0) {
			return Optional.empty();
		}

		// Whole cents, rounded down. A day cannot add up to a fee of more than an int holds.
		int fee = Math.toIntExact(totals.sumCents() * feePercent / 100);
		UUID transactionId = fee > 0
				? ledger.post(tenantId, LedgerAccount.TICKET_REVENUE, LedgerAccount.PLATFORM_FEE, fee)
				: null;
		return Optional.of(settlements.saveAndFlush(new Settlement(tenantId, day, Math.toIntExact(totals.count()),
				totals.sumCents(), feePercent, fee, transactionId)));
	}
}
