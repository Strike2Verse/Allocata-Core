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
 * Compares the ledger of one tenant with the charges, settlements and orders that should have caused it, and
 * reports every difference. It only reports: the ledger cannot be edited, so what to do about a difference is for a
 * person to decide, and a fix is a reversal.
 *
 * <p>It reads with plain SQL and does not use {@code LedgerService}, on purpose: the check must not rely
 * on the code it checks. All the reads of one tenant run in one read-only transaction at the isolation
 * level REPEATABLE READ, so they all see the same moment. Without that, a payment that commits between
 * two of the reads would look like a difference.
 */
@Service
public class ReconciliationService {

	/** At most this many differences of one kind are reported in one check, oldest first, so a broken ledger cannot flood a log. */
	static final int MAX_REPORTED = 100;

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

	/**
	 * The settlements with a fee whose ledger transaction is not the two rows {@code TICKET_REVENUE} +fee and
	 * {@code PLATFORM_FEE} -fee. A settlement with a fee of 0 has no ledger transaction and is left out.
	 */
	private static final String BAD_SETTLEMENT_ROWS = """
			select cast(s.id as text), s.fee_cents,
			       coalesce(sum(case when l.account = 'TICKET_REVENUE' then l.amount_cents end), 0),
			       coalesce(sum(case when l.account = 'PLATFORM_FEE' then l.amount_cents end), 0),
			       count(l.id)
			from settlements s
			left join ledger_entries l
			       on l.tenant_id = s.tenant_id and l.transaction_id = s.ledger_transaction_id
			where s.tenant_id = ? and s.fee_cents > 0
			group by s.id, s.fee_cents, s.day
			having coalesce(sum(case when l.account = 'TICKET_REVENUE' then l.amount_cents end), 0) <> s.fee_cents
			    or coalesce(sum(case when l.account = 'PLATFORM_FEE' then l.amount_cents end), 0) <> -s.fee_cents
			    or count(l.id) <> 2
			order by s.day, s.id
			limit ?
			""";

	/** The settlements whose stored sum is not the sum of the charges of their day (00:00 to 00:00 UTC) as they are now. */
	private static final String BAD_SETTLEMENT_SUMS = """
			select cast(s.id as text), s.gross_cents, d.total
			from settlements s
			cross join lateral (
			    select coalesce(sum(c.amount_cents), 0) as total
			    from charges c
			    where c.tenant_id = s.tenant_id
			      and c.created_at >= (cast(s.day as timestamp) at time zone 'UTC')
			      and c.created_at < (cast(s.day + 1 as timestamp) at time zone 'UTC')) d
			where s.tenant_id = ? and s.gross_cents <> d.total
			order by s.day, s.id
			limit ?
			""";

	/** The PAID orders that do not have exactly one charge, or whose charge is not the price. */
	private static final String BAD_PAID_ORDERS = """
			select cast(o.id as text), o.price_cents, count(c.id), coalesce(sum(c.amount_cents), 0)
			from orders o
			left join charges c on c.order_id = o.id
			where o.tenant_id = ? and o.status = 'PAID'
			group by o.id, o.price_cents, o.created_at
			having count(c.id) <> 1 or coalesce(sum(c.amount_cents), 0) <> o.price_cents
			order by o.created_at, o.id
			limit ?
			""";

	/** The charges whose order is missing or not PAID. */
	private static final String CHARGES_OF_UNPAID_ORDERS = """
			select cast(c.id as text)
			from charges c
			left join orders o on o.id = c.order_id
			where c.tenant_id = ? and (o.id is null or o.status <> 'PAID')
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

		// What the settlements say they took. The fee leaves the revenue and goes to the platform.
		long fees = sum("select coalesce(sum(fee_cents), 0) from settlements where tenant_id = ?", tenantId);
		long revenue = sum(
				"select coalesce(sum(amount_cents), 0) from ledger_entries where tenant_id = ? and account = 'TICKET_REVENUE'",
				tenantId);
		if (revenue != -charged + fees) {
			found.add(new Mismatch(ReconciliationCheck.TICKET_REVENUE_BALANCE, null, -charged + fees, revenue));
		}
		long platformFee = sum(
				"select coalesce(sum(amount_cents), 0) from ledger_entries where tenant_id = ? and account = 'PLATFORM_FEE'",
				tenantId);
		if (platformFee != -fees) {
			found.add(new Mismatch(ReconciliationCheck.PLATFORM_FEE_BALANCE, null, -fees, platformFee));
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
		}, tenantId, MAX_REPORTED);

		jdbc.query(BAD_SETTLEMENT_ROWS, rs -> {
			UUID settlement = UUID.fromString(rs.getString(1));
			long fee = rs.getLong(2);
			long revenueRow = rs.getLong(3);
			long feeRow = rs.getLong(4);
			long rows = rs.getLong(5);
			if (revenueRow != fee) {
				found.add(new Mismatch(ReconciliationCheck.SETTLEMENT_REVENUE_ROW, settlement, fee, revenueRow));
			}
			if (feeRow != -fee) {
				found.add(new Mismatch(ReconciliationCheck.SETTLEMENT_FEE_ROW, settlement, -fee, feeRow));
			}
			if (rows != 2) {
				found.add(new Mismatch(ReconciliationCheck.SETTLEMENT_ROW_COUNT, settlement, 2, rows));
			}
		}, tenantId, MAX_REPORTED);

		jdbc.query(BAD_SETTLEMENT_SUMS, rs -> {
			found.add(new Mismatch(ReconciliationCheck.SETTLEMENT_GROSS, UUID.fromString(rs.getString(1)),
					rs.getLong(3), rs.getLong(2)));
		}, tenantId, MAX_REPORTED);

		jdbc.query(BAD_PAID_ORDERS, rs -> {
			UUID order = UUID.fromString(rs.getString(1));
			long price = rs.getLong(2);
			long chargeCount = rs.getLong(3);
			long chargedSum = rs.getLong(4);
			if (chargeCount != 1) {
				found.add(new Mismatch(ReconciliationCheck.ORDER_CHARGE_COUNT, order, 1, chargeCount));
			}
			// With no charge the count already says so.
			if (chargeCount >= 1 && chargedSum != price) {
				found.add(new Mismatch(ReconciliationCheck.ORDER_CHARGE_AMOUNT, order, price, chargedSum));
			}
		}, tenantId, MAX_REPORTED);

		jdbc.query(CHARGES_OF_UNPAID_ORDERS, rs -> {
			found.add(new Mismatch(ReconciliationCheck.CHARGE_ORDER_NOT_PAID, UUID.fromString(rs.getString(1)), 1, 0));
		}, tenantId, MAX_REPORTED);
		return found;
	}

	private long sum(String sql, UUID tenantId) {
		Long value = jdbc.queryForObject(sql, Long.class, tenantId);
		return value == null ? 0 : value;
	}
}
