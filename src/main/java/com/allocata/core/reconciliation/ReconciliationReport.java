package com.allocata.core.reconciliation;

import java.util.List;
import java.util.UUID;

/**
 * What the reconciliation found for one tenant. An empty list means everything agrees.
 *
 * @param tenantId the tenant that was checked
 * @param mismatches the differences, tenant-wide ones first, then the charges, oldest first
 */
public record ReconciliationReport(UUID tenantId, List<Mismatch> mismatches) {

	public ReconciliationReport {
		mismatches = List.copyOf(mismatches);
	}

	public boolean ok() {
		return mismatches.isEmpty();
	}
}
