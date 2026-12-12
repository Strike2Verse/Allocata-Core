package com.allocata.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.security.JwtProperties;
import com.allocata.core.security.SecurityConfig;
import com.allocata.core.security.TokenService;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRole;
import com.nimbusds.jose.jwk.source.ImmutableSecret;

/**
 * Checks who gets past security: a request with a good token reaches the controller as that
 * user, and a missing, broken, expired or wrongly signed token gets a 401 in the normal error
 * format. Uses a small controller that exists only in this test. No database is needed.
 */
@WebMvcTest(controllers = JwtAuthTest.TestController.class,
		properties = "allocata.jwt.secret=" + JwtAuthTest.SECRET)
@Import({ JwtAuthTest.TestController.class, SecurityConfig.class, JwtProperties.class, TokenService.class })
class JwtAuthTest {

	static final String SECRET = "test-only-secret-with-at-least-32-characters";

	private static final String OTHER_SECRET = "a-different-test-secret-of-32-characters-or-more";

	@RestController
	static class TestController {

		@GetMapping("/test/me")
		String me(Authentication authentication) {
			return authentication.getName();
		}

	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	@Test
	void goodTokenReachesTheControllerAsThatUser() throws Exception {
		User user = new User(UUID.randomUUID(), "buyer@example.com", UserRole.BUYER);
		UUID id = UUID.randomUUID();
		ReflectionTestUtils.setField(user, "id", id);

		callWith("Bearer " + tokens.issue(user))
				.andExpect(status().isOk())
				.andExpect(content().string(id.toString()));
	}

	@Test
	void missingTokenIsRejected() throws Exception {
		expectUnauthorized(mockMvc.perform(get("/test/me")));
	}

	@Test
	void textThatIsNotATokenIsRejected() throws Exception {
		expectUnauthorized(callWith("Bearer not-a-token"));
	}

	@Test
	void expiredTokenIsRejected() throws Exception {
		// Well past the small clock difference the decoder allows.
		expectUnauthorized(callWith("Bearer " + sign(SECRET, Instant.now().minusSeconds(600))));
	}

	@Test
	void tokenSignedWithAnotherSecretIsRejected() throws Exception {
		expectUnauthorized(callWith("Bearer " + sign(OTHER_SECRET, Instant.now().plusSeconds(600))));
	}

	@Test
	void loginAndHealthNeedNoToken() throws Exception {
		// Neither exists in this small test app, so "not found" shows security let them through.
		mockMvc.perform(get("/actuator/health")).andExpect(status().isNotFound());
		mockMvc.perform(post("/auth/login")).andExpect(status().isNotFound());
	}

	private ResultActions callWith(String authorization) throws Exception {
		return mockMvc.perform(get("/test/me").header(HttpHeaders.AUTHORIZATION, authorization));
	}

	private void expectUnauthorized(ResultActions actions) throws Exception {
		actions.andExpect(status().isUnauthorized())
				.andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
				.andExpect(jsonPath("$.success").value(false))
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
				.andExpect(jsonPath("$.error.message").value("Login required"))
				.andExpect(jsonPath("$.trace_id").isNotEmpty());
	}

	private static String sign(String secret, Instant expiresAt) {
		SecretKeySpec key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.subject(UUID.randomUUID().toString())
				.issuedAt(expiresAt.minusSeconds(3600))
				.expiresAt(expiresAt)
				.build();
		return new NimbusJwtEncoder(new ImmutableSecret<>(key))
				.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
				.getTokenValue();
	}

}
