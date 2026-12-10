package com.allocata.core.auth;

import java.util.List;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.security.TokenService;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;

/**
 * Checks an email and password and hands out a token. Every kind of failure (unknown email,
 * wrong password, user without a password) gives the same error, so a caller cannot use the
 * login to find out which emails exist.
 */
@Service
public class AuthService {

	private static final String BAD_LOGIN = "Invalid email or password";

	private final UserRepository users;

	private final PasswordEncoder passwordEncoder;

	private final TokenService tokens;

	/** Compared against when the user is unknown, so a miss takes as long as a wrong password. */
	private final String decoyHash;

	public AuthService(UserRepository users, PasswordEncoder passwordEncoder, TokenService tokens) {
		this.users = users;
		this.passwordEncoder = passwordEncoder;
		this.tokens = tokens;
		this.decoyHash = passwordEncoder.encode("not-a-real-password");
	}

	public LoginResponse login(LoginRequest request) {
		if (request == null || isBlank(request.email()) || isBlank(request.password())) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED, "Email and password are required");
		}

		User user = findUser(request.email().trim());
		String hash = user == null ? null : user.getPasswordHash();
		boolean matches = passwordEncoder.matches(request.password(), hash == null ? decoyHash : hash);
		if (user == null || hash == null || !matches) {
			throw new ApiException(ErrorCode.UNAUTHORIZED, BAD_LOGIN);
		}

		return new LoginResponse(tokens.issue(user), "Bearer", tokens.ttl().toSeconds());
	}

	/** The one user with this email, or null if there is none or the email is ambiguous. */
	private User findUser(String email) {
		List<User> matches = users.findByEmail(email);
		return matches.size() == 1 ? matches.get(0) : null;
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}

}
