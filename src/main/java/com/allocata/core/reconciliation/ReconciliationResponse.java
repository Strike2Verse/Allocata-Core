package com.allocata.core.reconciliation;

import java.util.List;
import java.util.UUID;

/**
 * What the reconciliation found for the caller's tenant. {@code ok} is true when the list is empty.
 * Amounts are in cents, except for the checks that count rows or charges.
 */
public record ReconciliationResponse(boolean ok, List<Difference> mismatches) {

	/**
	 * One difference. {@code subjectId} is the charge, settlement or order it is about, or null for a
	 * difference of the whole tenant.
	 */
	public record Difference(ReconciliationCheck check, UUID subjectId, long expected, long actual) {
	}

	public static ReconciliationResponse from(ReconciliationReport report) {
		List<Difference> found = report.mismatches().stream()
				.map(m -> new Difference(m.check(), m.subjectId(), m.expected(), m.actual()))
				.toList();
		return new ReconciliationResponse(report.ok(), found);
	}
}
