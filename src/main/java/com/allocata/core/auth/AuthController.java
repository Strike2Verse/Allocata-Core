package com.allocata.core.auth;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.RequestIds;

import jakarta.servlet.http.HttpServletRequest;

/** Login endpoint. It is open to everyone, since you cannot have a token before you log in. */
@RestController
@RequestMapping("/auth")
public class AuthController {

	private final AuthService authService;

	public AuthController(AuthService authService) {
		this.authService = authService;
	}

	@PostMapping("/login")
	public ApiResponse<LoginResponse> login(@RequestBody LoginRequest request, HttpServletRequest http) {
		return ApiResponse.ok(authService.login(request), RequestIds.traceId(http));
	}

}
