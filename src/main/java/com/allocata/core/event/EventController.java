package com.allocata.core.event;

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

/**
 * The event endpoints. Creating is under {@code /admin}, so the security rule already limits it
 * to admins. Reading needs any valid login.
 */
@RestController
@Tag(name = "Events")
public class EventController {

	private static final Map<String, String> SORT_FIELDS = Map.of("starts_at", "startsAt", "name", "name");

	private final EventService eventService;

	public EventController(EventService eventService) {
		this.eventService = eventService;
	}

	@Operation(summary = "Create an event", description = "Admins only. A new event starts as DRAFT.")
	@PostMapping("/admin/events")
	@ResponseStatus(HttpStatus.CREATED)
	public ApiResponse<EventResponse> create(CurrentUser user, @Valid @RequestBody CreateEventRequest request,
			HttpServletRequest http) {
		return ApiResponse.ok(eventService.create(user, request), RequestIds.traceId(http));
	}

	@Operation(summary = "List events", description = "Buyers do not see DRAFT events. Sort by starts_at or name, with ,desc for reverse order.")
	@GetMapping("/events")
	public ApiResponse<PageResponse<EventResponse>> list(CurrentUser user,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = PageQuery.DEFAULT_SIZE) int size,
			@RequestParam(defaultValue = "starts_at") String sort,
			HttpServletRequest http) {
		Pageable pageable = PageQuery.of(page, size, sort, SORT_FIELDS);
		return ApiResponse.ok(eventService.list(user, pageable), RequestIds.traceId(http));
	}

	@Operation(summary = "Get one event", description = "A DRAFT event is NOT_FOUND for buyers.")
	@GetMapping("/events/{id}")
	public ApiResponse<EventResponse> get(CurrentUser user, @PathVariable UUID id, HttpServletRequest http) {
		return ApiResponse.ok(eventService.get(user, id), RequestIds.traceId(http));
	}

}
