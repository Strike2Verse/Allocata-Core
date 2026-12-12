package com.allocata.core.seat;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.security.CurrentUser;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/** The seat endpoints of an event. Adding is under {@code /admin}, so only admins can do it. */
@RestController
public class SeatController {

	private final SeatService seatService;

	public SeatController(SeatService seatService) {
		this.seatService = seatService;
	}

	@PostMapping("/admin/events/{eventId}/seats")
	@ResponseStatus(HttpStatus.CREATED)
	public ApiResponse<SeatResponse> create(CurrentUser user, @PathVariable UUID eventId,
			@Valid @RequestBody CreateSeatRequest request, HttpServletRequest http) {
		return ApiResponse.ok(seatService.create(user, eventId, request), RequestIds.traceId(http));
	}

	@GetMapping("/events/{eventId}/seats")
	public ApiResponse<List<SeatResponse>> list(CurrentUser user, @PathVariable UUID eventId,
			HttpServletRequest http) {
		return ApiResponse.ok(seatService.list(user, eventId), RequestIds.traceId(http));
	}

}
