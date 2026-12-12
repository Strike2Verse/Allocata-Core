package com.allocata.core.seat;

import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.PageQuery;
import com.allocata.core.api.PageResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/** The seat endpoints of an event. Adding is under {@code /admin}, so only admins can do it. */
@RestController
@Tag(name = "Seats")
public class SeatController {

	private static final Map<String, String> SORT_FIELDS = Map.of("label", "label", "price_cents", "priceCents");

	private final SeatService seatService;

	public SeatController(SeatService seatService) {
		this.seatService = seatService;
	}

	@Operation(summary = "Add a seat", description = "Admins only. A label can be used once in an event.")
	@PostMapping("/admin/events/{eventId}/seats")
	@ResponseStatus(HttpStatus.CREATED)
	public ApiResponse<SeatResponse> create(CurrentUser user, @PathVariable UUID eventId,
			@Valid @RequestBody CreateSeatRequest request, HttpServletRequest http) {
		return ApiResponse.ok(seatService.create(user, eventId, request), RequestIds.traceId(http));
	}

	@Operation(summary = "List the seats of an event", description = "Sort by label or price_cents, with ,desc for reverse order.")
	@GetMapping("/events/{eventId}/seats")
	public ApiResponse<PageResponse<SeatResponse>> list(CurrentUser user, @PathVariable UUID eventId,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = PageQuery.DEFAULT_SIZE) int size,
			@RequestParam(defaultValue = "label") String sort,
			HttpServletRequest http) {
		Pageable pageable = PageQuery.of(page, size, sort, SORT_FIELDS);
		return ApiResponse.ok(seatService.list(user, eventId, pageable), RequestIds.traceId(http));
	}

}
