package com.allocata.core.waitlist;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;
import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

/** The waitlist endpoint. Only buyers can use it, see {@code SecurityConfig}. */
@RestController
@Tag(name = "Waitlist")
public class WaitlistController {

	private final WaitlistService waitlist;

	public WaitlistController(WaitlistService waitlist) {
		this.waitlist = waitlist;
	}

	@Operation(summary = "Join the waitlist",
			description = "Buyers only. Allowed only when the event is on sale and has no free seat; "
					+ "otherwise 409 SEATS_AVAILABLE. A new entry gets 201 and its place in line. "
					+ "Joining again gets 200 with the same entry and the same place.")
	@PostMapping("/events/{eventId}/waitlist")
	public ResponseEntity<ApiResponse<WaitlistResponse>> join(CurrentUser user, @PathVariable UUID eventId,
			HttpServletRequest http) {
		WaitlistJoin joined = waitlist.join(user, eventId);
		HttpStatus status = joined.created() ? HttpStatus.CREATED : HttpStatus.OK;
		return ResponseEntity.status(status)
				.body(ApiResponse.ok(WaitlistResponse.from(joined), RequestIds.traceId(http)));
	}

	@Operation(summary = "See my place in the waitlist",
			description = "Buyers only. A waiting buyer gets their place in the line. A promoted buyer gets "
					+ "the status PROMOTED, no place, and the hold on the freed seat (hold_id and expires_at) to check "
					+ "out with before it ends. A buyer who missed the claim window gets the status EXPIRED. "
					+ "404 NOT_FOUND if the buyer never joined or was cancelled.")
	@GetMapping("/events/{eventId}/waitlist/me")
	public ApiResponse<WaitlistResponse> mine(CurrentUser user, @PathVariable UUID eventId, HttpServletRequest http) {
		return ApiResponse.ok(WaitlistResponse.from(waitlist.place(user, eventId)), RequestIds.traceId(http));
	}
}
