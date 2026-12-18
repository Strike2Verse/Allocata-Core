package com.allocata.core.order;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.idempotency.Idempotency;
import com.allocata.core.idempotency.IdempotencyKey;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/** The checkout endpoint. Only buyers can use it, see {@code SecurityConfig}. */
@RestController
@Tag(name = "Orders")
public class OrderController {

	private final OrderService orderService;

	private final Idempotency idempotency;

	public OrderController(OrderService orderService, Idempotency idempotency) {
		this.orderService = orderService;
		this.idempotency = idempotency;
	}

	@Operation(summary = "Check out a hold",
			description = "Buyers only. The hold becomes a PENDING order at the seat price. Asking again for the same "
					+ "hold returns the same order. An ended or overdue hold is HOLD_EXPIRED (410). "
					+ "A repeat with the same Idempotency-Key gets the same answer for 24 hours, "
					+ "or 409 REQUEST_IN_PROGRESS while the first request is still running.")
	@PostMapping("/orders")
	@ResponseStatus(HttpStatus.CREATED)
	public ApiResponse<OrderResponse> checkout(CurrentUser user,
			@RequestHeader(IdempotencyKey.HEADER) String idempotencyKey,
			@Valid @RequestBody CheckoutRequest request, HttpServletRequest http) {
		String asked = "POST /orders hold=" + request.holdId();
		OrderResponse order = idempotency.once(user, idempotencyKey, asked, OrderResponse.class,
				() -> orderService.checkout(user, request.holdId()));
		return ApiResponse.ok(order, RequestIds.traceId(http));
	}
}
