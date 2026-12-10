package com.allocata.core.auth;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * What a successful login returns: the token, how to send it, and how long it lasts.
 * The client sends it back as {@code Authorization: Bearer <access_token>}.
 */
public record LoginResponse(
		@JsonProperty("access_token") String accessToken,
		@JsonProperty("token_type") String tokenType,
		@JsonProperty("expires_in") long expiresInSeconds) {
}
