package com.allocata.core.reconciliation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Compares the ledger of one tenant with the charges that should have caused it, and reports every
 * difference. It only reports: the ledger cannot be edited, so what to do about a difference is for a
 * person to decide, and a fix is a reversal.
 *
 * <p>It reads with plain SQL and does not use {@code LedgerService}, on purpose: the check must not rely
 * on the code it checks. All the reads of one tenant run in one read-only transaction at the isolation
 * level REPEATABLE READ, so they all see the same moment. Without that, a payment that commits between
 * two of the reads would look like a difference.
 */
@Service
public class ReconciliationService {

	/** At most this many charges are reported in one check, oldest first, so a broken ledger cannot flood a log. */
	static final int MAX_CHARGES_REPORTED = 100;

	/**
	 * The charges whose ledger transaction is not the two rows {@code CASH} +amount and {@code TICKET_REVENUE}
	 * -amount. A free charge has no ledger transaction and is left out.
	 */
	private static final String BAD_CHARGES = """
			select cast(c.id as text), c.amount_cents,
			       coalesce(sum(case when l.account = 'CASH' then l.amount_cents end), 0),
			       coalesce(sum(case when l.account = 'TICKET_REVENUE' then l.amount_cents end), 0),
			       count(l.id)
			from charges c
			left join ledger_entries l
			       on l.tenant_id = c.tenant_id and l.transaction_id = c.ledger_transaction_id
			where c.tenant_id = ? and c.amount_cents > 0
			group by c.id, c.amount_cents, c.created_at
			having coalesce(sum(case when l.account = 'CASH' then l.amount_cents end), 0) <> c.amount_cents
			    or coalesce(sum(case when l.account = 'TICKET_REVENUE' then l.amount_cents end), 0) <> -c.amount_cents
			    or count(l.id) <> 2
			order by c.created_at, c.id
			limit ?
			""";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate snapshot;

	public ReconciliationService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.snapshot = new TransactionTemplate(transactionManager);
		this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.snapshot.setReadOnly(true);
	}

	/** Checks one tenant. */
	public ReconciliationReport check(UUID tenantId) {
		Objects.requireNonNull(tenantId, "tenantId");
		return snapshot.execute(status -> new ReconciliationReport(tenantId, findMismatches(tenantId)));
	}

	/** Runs inside the snapshot, so every read sees the same moment. */
	private List<Mismatch> findMismatches(UUID tenantId) {
		List<Mismatch> found = new ArrayList<>();

		long ledgerTotal = sum("select coalesce(sum(amount_cents), 0) from ledger_entries where tenant_id = ?", tenantId);
		if (ledgerTotal != 0) {
			found.add(new Mismatch(ReconciliationCheck.LEDGER_TOTAL, null, 0, ledgerTotal));
		}

		long charged = sum("select coalesce(sum(amount_cents), 0) from charges where tenant_id = ?", tenantId);
		long cash = sum("select coalesce(sum(amount_cents), 0) from ledger_entries where tenant_id = ? and account = 'CASH'",
				tenantId);
		if (cash != charged) {
			found.add(new Mismatch(ReconciliationCheck.CASH_BALANCE, null, charged, cash));
		}

		jdbc.query(BAD_CHARGES, rs -> {
			UUID charge = UUID.fromString(rs.getString(1));
			long amount = rs.getLong(2);
			long cashRow = rs.getLong(3);
			long revenueRow = rs.getLong(4);
			long rows = rs.getLong(5);
			if (cashRow != amount) {
				found.add(new Mismatch(ReconciliationCheck.CHARGE_CASH_ROW, charge, amount, cashRow));
			}
			if (revenueRow != -amount) {
				found.add(new Mismatch(ReconciliationCheck.CHARGE_REVENUE_ROW, charge, -amount, revenueRow));
			}
			if (rows != 2) {
				found.add(new Mismatch(ReconciliationCheck.CHARGE_ROW_COUNT, charge, 2, rows));
			}
		}, tenantId, MAX_CHARGES_REPORTED);
		return found;
	}

	private long sum(String sql, UUID tenantId) {
		Long value = jdbc.queryForObject(sql, Long.class, tenantId);
		return value == null ? 0 : value;
	}
}
