package com.allocata.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/** Checks {@code /chaos/fault} with the chaos profile, on throwaway Postgres and Redis containers. */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@ActiveProfiles("chaos")
@AutoConfigureMockMvc
@Testcontainers
class ChaosEndpointTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	/** Points the app and Flyway at the containers instead of the local stack. */
	@DynamicPropertySource
	static void serviceProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
		registry.add("spring.data.redis.host", REDIS::getHost);
		registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Test
	void anAdminSwitchesAFaultOnAndOff() throws Exception {
		String admin = bearer(UserRole.ADMIN);

		set(admin, "{\"fault\": \"PAUSE_RELAY\", \"seconds\": 60}")
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data[0].fault").value("PAUSE_RELAY"))
				.andExpect(jsonPath("$.data[0].ends_at").exists());
		mockMvc.perform(get("/chaos/fault").header(HttpHeaders.AUTHORIZATION, admin))
				.andExpect(jsonPath("$.data.length()").value(1));
		set(admin, "{\"fault\": \"PAUSE_RELAY\", \"seconds\": 0}")
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.length()").value(0));
	}

	@Test
	void aWrongRequestIsRefused() throws Exception {
		String admin = bearer(UserRole.ADMIN);

		for (String body : new String[] { "{\"fault\": \"PAUSE_RELAY\", \"seconds\": 301}",
				"{\"fault\": \"PAUSE_RELAY\", \"seconds\": -1}", "{\"fault\": \"PAUSE_RELAY\"}",
				"{\"seconds\": 10}", "{\"fault\": \"NOT_A_FAULT\", \"seconds\": 10}" }) {
			set(admin, body)
					.andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
		}
	}

	@Test
	void aBuyerIsRefused() throws Exception {
		set(bearer(UserRole.BUYER), "{\"fault\": \"PAUSE_RELAY\", \"seconds\": 10}")
				.andExpect(status().isForbidden());
	}

	private ResultActions set(String token, String body) throws Exception {
		return mockMvc.perform(post("/chaos/fault").header(HttpHeaders.AUTHORIZATION, token)
				.contentType(MediaType.APPLICATION_JSON)
				.content(body));
	}

	/** The header of a new user of a new tenant. */
	private String bearer(UserRole role) {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		return "Bearer " + tokens.issue(users.save(
				new User(tenant.getId(), UUID.randomUUID() + "@example.com", role)));
	}
}
