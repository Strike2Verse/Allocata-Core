package com.allocata.core.ledger;

import java.util.Map;

/**
 * The money of one tenant, worked out from the ledger rows at the moment of the request. A debit
 * balance is positive and a credit balance is negative, so after sales {@code CASH} is positive
 * and {@code TICKET_REVENUE} is negative. The total must be 0, and any other number means the
 * ledger is broken.
 */
public record BalanceResponse(Map<LedgerAccount, Long> accounts, long total) {
}
