package com.allocata.core.event;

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

/**
 * The event endpoints. Creating is under {@code /admin}, so the security rule already limits it
 * to admins. Reading needs any valid login.
 */
@RestController
public class EventController {

	private final EventService eventService;

	public EventController(EventService eventService) {
		this.eventService = eventService;
	}

	@PostMapping("/admin/events")
	@ResponseStatus(HttpStatus.CREATED)
	public ApiResponse<EventResponse> create(CurrentUser user, @Valid @RequestBody CreateEventRequest request,
			HttpServletRequest http) {
		return ApiResponse.ok(eventService.create(user, request), RequestIds.traceId(http));
	}

	@GetMapping("/events")
	public ApiResponse<List<EventResponse>> list(CurrentUser user, HttpServletRequest http) {
		return ApiResponse.ok(eventService.list(user), RequestIds.traceId(http));
	}

	@GetMapping("/events/{id}")
	public ApiResponse<EventResponse> get(CurrentUser user, @PathVariable UUID id, HttpServletRequest http) {
		return ApiResponse.ok(eventService.get(user, id), RequestIds.traceId(http));
	}

}
