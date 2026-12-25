package com.allocata.core.charge;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.idempotency.IdempotencyKey;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/** The payment endpoint. Only buyers can use it, see {@code SecurityConfig}. */
@RestController
@Tag(name = "Ledger")
public class ChargeController {

	private final ChargeService charges;

	public ChargeController(ChargeService charges) {
		this.charges = charges;
	}

	@Operation(summary = "Pay an order",
			description = "Buyers only. Pays the whole price of the buyer's PENDING order (the payment is pretend). "
					+ "The order becomes PAID, its seat SOLD, and the money is written to the ledger. "
					+ "The Idempotency-Key is required: a new charge gets 201, and a repeat of the same key and order "
					+ "gets 200 with the same charge and changes nothing. The same key for another order is "
					+ "VALIDATION_FAILED (400). An order that is not the buyer's is NOT_FOUND (404), an order that is "
					+ "not pending or an event that is not on sale is INVALID_STATE_TRANSITION (409), and an ended "
					+ "hold is HOLD_EXPIRED (410).")
	@PostMapping("/ledger/charges")
	public ResponseEntity<ApiResponse<ChargeResponse>> charge(CurrentUser user,
			@RequestHeader(IdempotencyKey.HEADER) String idempotencyKey,
			@Valid @RequestBody ChargeRequest request, HttpServletRequest http) {
		ChargeService.Result result = charges.charge(user, request.orderId(), idempotencyKey);
		HttpStatus status = result.repeated() ? HttpStatus.OK : HttpStatus.CREATED;
		return ResponseEntity.status(status)
				.body(ApiResponse.ok(ChargeResponse.from(result.charge()), RequestIds.traceId(http)));
	}
}
