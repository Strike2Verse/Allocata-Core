package com.allocata.core.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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

	private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

	private final ChargeRepository charges;
	private final SettlementRepository settlements;
	private final LedgerService ledger;
	private final TransactionTemplate transaction;

	public SettlementService(ChargeRepository charges, SettlementRepository settlements, LedgerService ledger,
			PlatformTransactionManager transactionManager) {
		this.charges = charges;
		this.settlements = settlements;
		this.ledger = ledger;
		// A template, not @Transactional, so settleDueDays can call settle below and still get one
		// transaction for each day.
		this.transaction = new TransactionTemplate(transactionManager);
	}

	/**
	 * The result of settling every due day.
	 *
	 * @param settled how many days were settled
	 * @param failed how many days could not be settled; they are still due, so the next run tries them again
	 */
	public record Run(int settled, int failed) {
	}

	/**
	 * Settles every day that is over and not settled yet, for every tenant that had charges on it, oldest
	 * day first. If the app was down for some days, the next run settles all of them. Today is never
	 * settled, and a day without charges is skipped. It is safe to run again, or to run in two places at once:
	 * a day that is settled is not due, and a day that two runs reach together is settled by one of them. Each day is its own transaction, and a day that fails
	 * is logged and counted, and does not stop the others.
	 *
	 * @param feePercent the platform's share, from 0 to 100
	 * @throws IllegalArgumentException if the percent is not from 0 to 100; nothing is settled
	 */
	public Run settleDueDays(int feePercent) {
		checkPercent(feePercent);
		Instant startOfToday = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant();
		int settled = 0;
		int failed = 0;
		for (DueDay due : settlements.findDueDays(startOfToday)) {
			try {
				if (settle(due.tenantId(), due.day(), feePercent).isPresent()) {
					settled++;
				}
			}
			catch (RuntimeException e) {
				failed++;
				log.warn("Could not settle day {} of tenant {}", due.day(), due.tenantId(), e);
			}
		}
		return new Run(settled, failed);
	}

	/**
	 * Settles one day of one tenant. The fee is the sum of the charges times the percent, rounded down.
	 * A fee of 0 makes a settlement row and no posting, because the ledger refuses an amount of 0.
	 *
	 * @param feePercent the platform's share, from 0 to 100
	 * @return the settlement, or empty if this call settled nothing: the tenant had no charges that day, or the
	 *         day was already settled, by an earlier run or by another run at the same moment (nothing is saved)
	 * @throws IllegalArgumentException if the day is not over yet (a charge could still come in), or the
	 *         percent is not from 0 to 100; these are mistakes of the caller and nothing is written
	 */
	public Optional<Settlement> settle(UUID tenantId, LocalDate day, int feePercent) {
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(day, "day");
		checkPercent(feePercent);
		// Today is not over, so a charge made later today would be missed for good.
		if (!day.isBefore(LocalDate.now(ZoneOffset.UTC))) {
			throw new IllegalArgumentException("Only a day that is over can be settled");
		}

		try {
			return transaction.execute(status -> settleInTransaction(tenantId, day, feePercent));
		}
		catch (DataIntegrityViolationException e) {
			// Another run settled the same day at the same moment. The unique key let it save first, and this
			// transaction was rolled back with its posting, so the fee is posted once. If the day is not
			// settled, the error was something else.
			if (settlements.findByTenantIdAndDay(tenantId, day).isPresent()) {
				return Optional.empty();
			}
			throw e;
		}
	}

	private static void checkPercent(int feePercent) {
		if (feePercent < 0 || feePercent > 100) {
			throw new IllegalArgumentException("The fee percent must be from 0 to 100");
		}
	}

	/** Runs inside the transaction: the posting and the settlement row are saved together, or not at all. */
	private Optional<Settlement> settleInTransaction(UUID tenantId, LocalDate day, int feePercent) {
		// The usual repeat: the day is already settled, so nothing is added up or posted.
		if (settlements.findByTenantIdAndDay(tenantId, day).isPresent()) {
			return Optional.empty();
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
