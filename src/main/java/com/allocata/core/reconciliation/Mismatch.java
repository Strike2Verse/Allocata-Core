package com.allocata.core.reconciliation;

import java.util.UUID;

/**
 * One difference found by the reconciliation. It holds only ids and numbers, so it can be logged.
 *
 * @param check which comparison failed
 * @param subjectId the charge, settlement or order the difference is about, or null for a difference of the whole tenant
 * @param expected what the other side says it should be, in cents (a number of rows or of charges for the checks
 *        that count)
 * @param actual what the ledger says, in the same unit
 */
public record Mismatch(ReconciliationCheck check, UUID subjectId, long expected, long actual) {
}
