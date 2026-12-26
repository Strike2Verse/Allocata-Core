package com.allocata.core.chaos;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.api.RequestIds;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Switches faults on and off, to see how the app copes. It exists only with the {@code chaos} profile, and only admins
 * can use it, see {@code SecurityConfig}. A fault affects the whole system, not one tenant.
 */
@RestController
@Profile("chaos")
@Tag(name = "Chaos")
public class ChaosController {

	private final FaultStore faults;

	public ChaosController(FaultStore faults) {
		this.faults = faults;
	}

	@Operation(summary = "Switch a fault on or off",
			description = "Admins only, with the chaos profile. The fault stays on for the given seconds and then ends "
					+ "by itself. 0 seconds switches it off. The answer lists the faults that are on.")
	@PostMapping("/chaos/fault")
	public ApiResponse<List<FaultResponse>> set(@RequestBody FaultRequest request, HttpServletRequest http) {
		if (request.fault() == null || request.seconds() == null || request.seconds() < 0) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED, "Send a fault and seconds of 0 or more");
		}
		if (request.seconds() == 0) {
			faults.stop(request.fault());
		}
		else {
			Duration time = Duration.ofSeconds(request.seconds());
			if (time.compareTo(faults.longest()) > 0) {
				throw new ApiException(ErrorCode.VALIDATION_FAILED,
						"A fault lasts at most " + faults.longest().toSeconds() + " seconds");
			}
			faults.start(request.fault(), time);
		}
		return list(http);
	}

	@Operation(summary = "See the faults that are on", description = "Admins only, with the chaos profile.")
	@GetMapping("/chaos/fault")
	public ApiResponse<List<FaultResponse>> list(HttpServletRequest http) {
		List<FaultResponse> on = faults.active().entrySet().stream()
				.map(entry -> new FaultResponse(entry.getKey(), entry.getValue()))
				.sorted(Comparator.comparing(FaultResponse::fault))
				.toList();
		return ApiResponse.ok(on, RequestIds.traceId(http));
	}
}
