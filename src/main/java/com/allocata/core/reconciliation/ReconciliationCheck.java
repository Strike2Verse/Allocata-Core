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
	CHARGE_ROW_COUNT,

	/** The balance of {@code TICKET_REVENUE} is minus the charges plus the settlement fees. */
	TICKET_REVENUE_BALANCE,

	/** The balance of {@code PLATFORM_FEE} is minus the sum of the settlement fees. */
	PLATFORM_FEE_BALANCE,

	/** The {@code TICKET_REVENUE} row of a settlement's ledger transaction is the fee. */
	SETTLEMENT_REVENUE_ROW,

	/** The {@code PLATFORM_FEE} row of a settlement's ledger transaction is minus the fee. */
	SETTLEMENT_FEE_ROW,

	/** A settlement's ledger transaction has exactly two rows. */
	SETTLEMENT_ROW_COUNT,

	/** The sum stored in a settlement is the sum of the charges of its day, as they are now. */
	SETTLEMENT_GROSS,

	/** A PAID order has exactly one charge. */
	ORDER_CHARGE_COUNT,

	/** The charge of a PAID order is the price of the order. */
	ORDER_CHARGE_AMOUNT,

	/** A charge belongs to an order that is PAID. */
	CHARGE_ORDER_NOT_PAID
}
