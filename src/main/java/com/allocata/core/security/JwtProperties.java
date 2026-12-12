package com.allocata.core.security;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Settings for the login tokens, read from {@code allocata.jwt.*} in application.yml
 * (which takes them from {@code .env}). The secret signs every token, so a weak or
 * missing one stops the app from starting instead of failing quietly later.
 */
@Component
@ConfigurationProperties(prefix = "allocata.jwt")
public class JwtProperties {

	/** HS256 needs a key of at least 256 bits, which is 32 bytes. */
	static final int MIN_SECRET_BYTES = 32;

	private String secret;

	private Duration ttl = Duration.ofMinutes(60);

	@PostConstruct
	void check() {
		if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
			throw new IllegalStateException(
					"JWT_SECRET must be at least " + MIN_SECRET_BYTES + " characters long");
		}
		if (ttl == null || ttl.isZero() || ttl.isNegative()) {
			throw new IllegalStateException("JWT_TTL_MINUTES must be greater than zero");
		}
	}

	/** The key that both signs new tokens and checks incoming ones. */
	SecretKey signingKey() {
		return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
	}

	public String getSecret() {
		return secret;
	}

	public void setSecret(String secret) {
		this.secret = secret;
	}

	public Duration getTtl() {
		return ttl;
	}

	public void setTtl(Duration ttl) {
		this.ttl = ttl;
	}

}
