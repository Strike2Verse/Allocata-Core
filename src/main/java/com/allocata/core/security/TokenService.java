package com.allocata.core.security;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Service;

import com.allocata.core.user.User;
import com.nimbusds.jose.jwk.source.ImmutableSecret;

/**
 * Creates the signed login token (a JWT, signed with HS256 and the secret from {@code .env}).
 * The token carries the user id (subject), the tenant id and the role, and expires after
 * the configured lifetime. There are no refresh tokens: when it expires, the user logs in again.
 */
@Service
public class TokenService {

	public static final String TENANT_CLAIM = "tenant_id";

	public static final String ROLE_CLAIM = "role";

	private final JwtEncoder encoder;

	private final Duration ttl;

	public TokenService(JwtProperties properties) {
		SecretKey key = new SecretKeySpec(properties.getSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
		this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
		this.ttl = properties.getTtl();
	}

	public String issue(User user) {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.subject(user.getId().toString())
				.claim(TENANT_CLAIM, user.getTenantId().toString())
				.claim(ROLE_CLAIM, user.getRole().name())
				.issuedAt(now)
				.expiresAt(now.plus(ttl))
				.build();
		JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
		return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
	}

	/** How long a token lives, so the login response can tell the client. */
	public Duration ttl() {
		return ttl;
	}

}
