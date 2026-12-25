package com.allocata.core.ledger;

import java.util.EnumMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/** Reads the ledger of the caller's tenant. Only admins can use it, see {@code SecurityConfig}. */
@RestController
@Tag(name = "Ledger")
public class LedgerController {

	private final LedgerService ledger;

	public LedgerController(LedgerService ledger) {
		this.ledger = ledger;
	}

	@Operation(summary = "See the balance of each account",
			description = "Admins only. The balance of every account of the admin's tenant, each one worked out "
					+ "by adding up its ledger rows, and the total of all rows, which must be 0. "
					+ "A debit balance is positive and a credit balance is negative.")
	@GetMapping("/ledger/balance")
	public ApiResponse<BalanceResponse> balance(CurrentUser user, HttpServletRequest http) {
		Map<LedgerAccount, Long> accounts = new EnumMap<>(LedgerAccount.class);
		for (LedgerAccount account : LedgerAccount.values()) {
			accounts.put(account, ledger.balance(user.tenantId(), account));
		}
		return ApiResponse.ok(new BalanceResponse(accounts, ledger.total(user.tenantId())),
				RequestIds.traceId(http));
	}
}
