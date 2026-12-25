package com.allocata.core.reconciliation;

/** The things the reconciliation compares, each named in the report and in the log. */
public enum ReconciliationCheck {

	/** All the ledger rows of the tenant add up to 0. */
	LEDGER_TOTAL,

	/** The balance of {@code CASH} equals the sum of the tenant's charges. */
	CASH_BALANCE,

	/** The {@code CASH} row of a charge's ledger transaction is the amount of the charge. */
	CHARGE_CASH_ROW,

	/** The {@code TICKET_REVENUE} row of a charge's ledger transaction is minus the amount of the charge. */
	CHARGE_REVENUE_ROW,

	/** A charge's ledger transaction has exactly two rows. */
	CHARGE_ROW_COUNT
}
