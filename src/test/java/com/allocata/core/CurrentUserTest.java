package com.allocata.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.security.CurrentUser;
import com.allocata.core.security.JwtProperties;
import com.allocata.core.security.SecurityConfig;
import com.allocata.core.security.TokenService;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRole;
import com.nimbusds.jose.jwk.source.ImmutableSecret;

/**
 * Checks that a controller learns the user and tenant from the token and from nothing else:
 * another tenant's id sent in a header, the URL or the body changes nothing. Uses a small
 * controller that exists only in this test. No database is needed.
 */
@WebMvcTest(controllers = CurrentUserTest.TestController.class,
		properties = "allocata.jwt.secret=" + CurrentUserTest.SECRET)
@Import({ CurrentUserTest.TestController.class, SecurityConfig.class, JwtProperties.class, TokenService.class })
class CurrentUserTest {

	static final String SECRET = "test-only-secret-with-at-least-32-characters";

	@RestController
	static class TestController {

		@PostMapping("/test/whoami")
		CurrentUser whoami(CurrentUser user) {
			return user;
		}

	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	private final UUID userId = UUID.randomUUID();

	private final UUID tenantId = UUID.randomUUID();

	@Test
	void userTenantAndRoleComeFromTheToken() throws Exception {
		mockMvc.perform(post("/test/whoami").header(HttpHeaders.AUTHORIZATION, "Bearer " + buyerToken()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.userId").value(userId.toString()))
				.andExpect(jsonPath("$.tenantId").value(tenantId.toString()))
				.andExpect(jsonPath("$.role").value("BUYER"));
	}

	@Test
	void tenantSentByTheCallerIsIgnored() throws Exception {
		String other = UUID.randomUUID().toString();

		mockMvc.perform(post("/test/whoami?tenantId=" + other)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + buyerToken())
				.header("X-Tenant-ID", other)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"tenantId\":\"" + other + "\",\"role\":\"ADMIN\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.tenantId").value(tenantId.toString()))
				.andExpect(jsonPath("$.role").value("BUYER"));
	}

	@Test
	void signedTokenWithoutATenantIsRejected() throws Exception {
		SecretKeySpec key = new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.subject(userId.toString())
				.claim(TokenService.ROLE_CLAIM, "BUYER")
				.issuedAt(Instant.now())
				.expiresAt(Instant.now().plusSeconds(600))
				.build();
		String token = new NimbusJwtEncoder(new ImmutableSecret<>(key))
				.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
				.getTokenValue();

		mockMvc.perform(post("/test/whoami").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
	}

	private String buyerToken() {
		User user = new User(tenantId, "buyer@example.com", UserRole.BUYER);
		ReflectionTestUtils.setField(user, "id", userId);
		return tokens.issue(user);
	}

}
