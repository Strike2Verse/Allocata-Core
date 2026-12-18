package com.allocata.core.hold;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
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

/** The hold endpoint. Only buyers can use it, see {@code SecurityConfig}. */
@RestController
@Tag(name = "Holds")
public class HoldController {

	private final HoldService holdService;

	private final HoldReleaseService releaseService;

	private final Idempotency idempotency;

	public HoldController(HoldService holdService, HoldReleaseService releaseService, Idempotency idempotency) {
		this.holdService = holdService;
		this.releaseService = releaseService;
		this.idempotency = idempotency;
	}

	@Operation(summary = "Hold a seat",
			description = "Buyers only. The seat is held for 10 minutes. A buyer can hold one seat per event. "
					+ "A repeat with the same Idempotency-Key gets the same answer for 24 hours, "
					+ "or 409 REQUEST_IN_PROGRESS while the first request is still running.")
	@PostMapping("/events/{eventId}/holds")
	@ResponseStatus(HttpStatus.CREATED)
	public ApiResponse<HoldResponse> create(CurrentUser user, @PathVariable UUID eventId,
			@RequestHeader(IdempotencyKey.HEADER) String idempotencyKey,
			@Valid @RequestBody CreateHoldRequest request, HttpServletRequest http) {
		String asked = "POST /events/" + eventId + "/holds seat=" + request.seatId();
		HoldResponse hold = idempotency.once(user, idempotencyKey, asked, HoldResponse.class,
				() -> HoldResponse.from(holdService.hold(user, eventId, request.seatId())));
		return ApiResponse.ok(hold, RequestIds.traceId(http));
	}

	@Operation(summary = "Release a hold",
			description = "Buyers only. The hold ends, its PENDING order is cancelled and the seat is free again. "
					+ "Releasing a hold that is already released changes nothing; an expired hold is HOLD_EXPIRED (410).")
	@PostMapping("/holds/{id}/release")
	public ApiResponse<HoldResponse> release(CurrentUser user, @PathVariable UUID id, HttpServletRequest http) {
		return ApiResponse.ok(HoldResponse.from(releaseService.release(user, id)), RequestIds.traceId(http));
	}
}
