package com.allocata.core.auth;

/** The body of {@code POST /auth/login}. */
public record LoginRequest(String email, String password) {
}
