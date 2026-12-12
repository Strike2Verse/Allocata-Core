package com.allocata.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.allocata.core.security.AdminPingController;
import com.allocata.core.security.JwtProperties;
import com.allocata.core.security.SecurityConfig;
import com.allocata.core.security.TokenService;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRole;

/**
 * Checks the admin rule on the real {@code /admin/ping} route: an ADMIN gets through, a BUYER
 * is refused with 403, and a caller with no token gets 401. No database is needed.
 */
@WebMvcTest(controllers = AdminPingController.class,
		properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@Import({ SecurityConfig.class, JwtProperties.class, TokenService.class })
class AdminRouteTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	@Test
	void adminCanCallAnAdminRoute() throws Exception {
		callAs(UserRole.ADMIN)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.data").value("pong"));
	}

	@Test
	void buyerIsForbidden() throws Exception {
		callAs(UserRole.BUYER)
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.success").value(false))
				.andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
				.andExpect(jsonPath("$.data").doesNotExist())
				.andExpect(jsonPath("$.trace_id").isNotEmpty());
	}

	@Test
	void callerWithoutATokenIsUnauthorized() throws Exception {
		mockMvc.perform(get("/admin/ping"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
	}

	/** Calls the route with a real token for a made-up user of this role. */
	private ResultActions callAs(UserRole role) throws Exception {
		User user = new User(UUID.randomUUID(), "user@example.com", role);
		ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
		return mockMvc.perform(get("/admin/ping").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user)));
	}

}
