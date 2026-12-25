package com.allocata.core.ledger;

/**
 * The accounts the ledger knows. Each ledger row names one of them as text, using the enum name.
 * An amount is positive on the account that is debited and negative on the account that is
 * credited, so a payment of 5000 cents is {@code CASH +5000} and {@code TICKET_REVENUE -5000}.
 */
public enum LedgerAccount {

	/** The money the platform has received from buyers. */
	CASH,

	/** What was earned by selling tickets. */
	TICKET_REVENUE,

	/** What the platform keeps as its fee. It is a credit balance, so it is negative, like {@code TICKET_REVENUE}. */
	PLATFORM_FEE
}
