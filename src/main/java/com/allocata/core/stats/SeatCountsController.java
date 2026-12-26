package com.allocata.core.stats;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/** Numbers for the dashboard. Under {@code /admin}, so only admins get here. */
@RestController
@Tag(name = "Telemetry")
public class SeatCountsController {

	private final SeatRepository seats;
	private final SeatHoldRepository holds;

	public SeatCountsController(SeatRepository seats, SeatHoldRepository holds) {
		this.seats = seats;
		this.holds = holds;
	}

	@Operation(summary = "Count free seats and active holds",
			description = "Admins only. The free seats of the events on sale and the active holds of the admin's "
					+ "tenant, counted in the database at the moment of the request.")
	@GetMapping("/admin/seat-counts")
	public ApiResponse<SeatCountsResponse> seatCounts(CurrentUser user, HttpServletRequest http) {
		return ApiResponse.ok(new SeatCountsResponse(seats.countFreeSeatsOnSale(user.tenantId()),
				holds.countByTenantIdAndStatus(user.tenantId(), HoldStatus.ACTIVE)), RequestIds.traceId(http));
	}
}
