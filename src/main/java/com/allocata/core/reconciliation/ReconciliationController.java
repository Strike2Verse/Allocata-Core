package com.allocata.core.reconciliation;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Lets an admin run the reconciliation for their own tenant and read the result. Only admins can use it,
 * see {@code SecurityConfig}. The tenant comes from the token, never from the request, so nobody can check
 * another tenant.
 */
@RestController
@Tag(name = "Ledger")
public class ReconciliationController {

	private final ReconciliationService reconciliation;

	public ReconciliationController(ReconciliationService reconciliation) {
		this.reconciliation = reconciliation;
	}

	@Operation(summary = "Check the ledger against charges, settlements and orders",
			description = "Admins only. Runs the reconciliation for the admin's tenant now and lists every "
					+ "difference, at most 100 of each kind. It only reports and never changes anything. "
					+ "An empty list means everything agrees.")
	@GetMapping("/ledger/reconciliation")
	public ApiResponse<ReconciliationResponse> check(CurrentUser user, HttpServletRequest http) {
		ReconciliationReport report = reconciliation.check(user.tenantId());
		return ApiResponse.ok(ReconciliationResponse.from(report), RequestIds.traceId(http));
	}
}
