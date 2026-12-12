package com.allocata.core.security;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;

import jakarta.servlet.http.HttpServletRequest;

/**
 * A small admin-only route with no data, to show that the role rule works. The real admin
 * endpoints come in Phase 10; this can be removed once they exist.
 */
@RestController
public class AdminPingController {

	@GetMapping("/admin/ping")
	public ApiResponse<String> ping(HttpServletRequest request) {
		return ApiResponse.ok("pong", RequestIds.traceId(request));
	}

}
