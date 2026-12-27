package com.allocata.core.stats;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitBreakerFactory;
import com.allocata.core.notification.NotificationSender;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/** The breaker for the dashboard. Under {@code /admin}, so only admins get here. */
@RestController
@Tag(name = "Telemetry")
public class BreakerStateController {

	private final CircuitBreaker breaker;

	public BreakerStateController(CircuitBreakerFactory breakers) {
		this.breaker = breakers.named(NotificationSender.BREAKER_NAME);
	}

	@Operation(summary = "See the state of the notification circuit breaker",
			description = "Admins only. CLOSED, OPEN or HALF_OPEN, for this instance of the app and all tenants. An "
					+ "open breaker stays OPEN until the first send after its cooldown.")
	@GetMapping("/admin/breaker-state")
	public ApiResponse<BreakerStateResponse> breakerState(HttpServletRequest http) {
		return ApiResponse.ok(new BreakerStateResponse(breaker.state()), RequestIds.traceId(http));
	}
}
