package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import com.allocata.core.auth.AuthController;
import com.allocata.core.auth.AuthService;
import com.allocata.core.security.JwtProperties;
import com.allocata.core.security.SecurityConfig;
import com.allocata.core.security.TokenService;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.jayway.jsonpath.JsonPath;

/**
 * Sends real login requests through the web layer, with the real password check and token
 * signing but a stand-in for the user table. The main point: a wrong password, an unknown
 * email, a user with no password and an ambiguous email all get the very same 401, so a
 * caller cannot use the login to learn which emails exist. All users and passwords are fake.
 */
@WebMvcTest(controllers = AuthController.class, properties = "allocata.jwt.secret=" + LoginTest.SECRET)
@Import({ AuthService.class, TokenService.class, SecurityConfig.class, JwtProperties.class })
class LoginTest {

	// Set as a property so it wins over the real secret from .env, which application.yml reads.
	static final String SECRET = "test-only-secret-with-at-least-32-characters";

	private static final String EMAIL = "buyer@example.com";

	private static final String PASSWORD = "right-password";

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@MockitoBean
	private UserRepository users;

	private User buyer;

	@BeforeEach
	void setUp() {
		buyer = new User(UUID.randomUUID(), EMAIL, UserRole.BUYER, passwordEncoder.encode(PASSWORD));
		// The database normally assigns the id.
		ReflectionTestUtils.setField(buyer, "id", UUID.randomUUID());
		when(users.findByEmail(EMAIL)).thenReturn(List.of(buyer));
	}

	@Test
	void rightPasswordReturnsASignedTokenWithUserTenantAndRole() throws Exception {
		MvcResult result = login(EMAIL, PASSWORD)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.data.token_type").value("Bearer"))
				.andExpect(jsonPath("$.data.expires_in").value(3600))
				.andReturn();

		String token = JsonPath.read(result.getResponse().getContentAsString(), "$.data.access_token");
		// Decoding checks the signature too, so a token signed with another secret would fail here.
		Jwt jwt = NimbusJwtDecoder
				.withSecretKey(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
				.macAlgorithm(MacAlgorithm.HS256).build().decode(token);

		assertThat(jwt.getSubject()).isEqualTo(buyer.getId().toString());
		assertThat(jwt.getClaimAsString("tenant_id")).isEqualTo(buyer.getTenantId().toString());
		assertThat(jwt.getClaimAsString("role")).isEqualTo("BUYER");
		assertThat(jwt.getExpiresAt()).isAfter(jwt.getIssuedAt());
	}

	@Test
	void wrongPasswordIsRejectedWith401() throws Exception {
		expectUnauthorized(login(EMAIL, "wrong-password"));
	}

	@Test
	void unknownEmailIsRejectedWith401() throws Exception {
		expectUnauthorized(login("nobody@example.com", PASSWORD));
	}

	@Test
	void wrongPasswordAndUnknownEmailGetTheSameError() throws Exception {
		Object wrongPassword = errorOf(login(EMAIL, "wrong-password").andReturn());
		Object unknownEmail = errorOf(login("nobody@example.com", "wrong-password").andReturn());

		assertThat(wrongPassword).isEqualTo(unknownEmail);
	}

	@Test
	void userWithoutAPasswordIsRejectedWithTheSame401() throws Exception {
		when(users.findByEmail("new@example.com"))
				.thenReturn(List.of(new User(UUID.randomUUID(), "new@example.com", UserRole.BUYER)));

		expectUnauthorized(login("new@example.com", PASSWORD));
	}

	@Test
	void sameEmailInTwoTenantsIsRejectedWithTheSame401() throws Exception {
		User other = new User(UUID.randomUUID(), EMAIL, UserRole.BUYER, passwordEncoder.encode(PASSWORD));
		ReflectionTestUtils.setField(other, "id", UUID.randomUUID());
		when(users.findByEmail(EMAIL)).thenReturn(List.of(buyer, other));

		expectUnauthorized(login(EMAIL, PASSWORD));
	}

	@Test
	void missingEmailOrPasswordIsAValidationError() throws Exception {
		for (String body : List.of("{}", "{\"email\":\"" + EMAIL + "\"}", "{\"password\":\"x\"}",
				"{\"email\":\" \",\"password\":\"x\"}")) {
			mockMvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
					.andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
		}
	}

	private ResultActions login(String email, String password)
			throws Exception {
		String body = "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
		return mockMvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private void expectUnauthorized(ResultActions actions) throws Exception {
		actions.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.success").value(false))
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
				.andExpect(jsonPath("$.error.message").value("Invalid email or password"))
				.andExpect(jsonPath("$.data").doesNotExist());
	}

	private Object errorOf(MvcResult result) throws Exception {
		Map<String, Object> error = JsonPath.read(result.getResponse().getContentAsString(), "$.error");
		return error;
	}

}
