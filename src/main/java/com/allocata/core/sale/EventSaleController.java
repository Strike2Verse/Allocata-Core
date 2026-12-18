package com.allocata.core.sale;

import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.event.EventResponse;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/** Putting an event on sale and closing it. Under {@code /admin}, so only admins get here. */
@RestController
@Tag(name = "Events")
public class EventSaleController {

	private final EventSaleService sales;

	public EventSaleController(EventSaleService sales) {
		this.sales = sales;
	}

	@Operation(summary = "Put an event on sale",
			description = "Admins only. A DRAFT event with seats becomes ON_SALE. Asking again is safe.")
	@PostMapping("/admin/events/{id}/publish")
	public ApiResponse<EventResponse> publish(CurrentUser user, @PathVariable UUID id, HttpServletRequest http) {
		return ApiResponse.ok(sales.publish(user, id), RequestIds.traceId(http));
	}

	@Operation(summary = "Close an event",
			description = "Admins only. An ON_SALE event becomes CLOSED and takes no new holds. Holds that already exist expire as usual. Asking again is safe.")
	@PostMapping("/admin/events/{id}/close")
	public ApiResponse<EventResponse> close(CurrentUser user, @PathVariable UUID id, HttpServletRequest http) {
		return ApiResponse.ok(sales.close(user, id), RequestIds.traceId(http));
	}
}
