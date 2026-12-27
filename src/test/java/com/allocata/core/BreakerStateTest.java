package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.notification.FakeNotificationProvider;
import com.allocata.core.notification.Notification;
import com.allocata.core.notification.NotificationException;
import com.allocata.core.notification.NotificationSender;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Checks {@code GET /admin/breaker-state} on throwaway Postgres and Redis containers. The breaker window and cooldown
 * are very small here, so two failed sends open it and the test hardly waits. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.breaker.window-size=2", "allocata.breaker.cooldown=200ms" })
@AutoConfigureMockMvc
@Testcontainers
class BreakerStateTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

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
	private NotificationSender sender;

	@Autowired
	private FakeNotificationProvider provider;

	@Autowired
	private TokenService tokens;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Test
	void theStateFollowsTheBreaker() throws Exception {
		String token = bearer(UserRole.ADMIN);
		Notification message = new Notification("buyer@example.com", "fake subject", "fake text");
		expectState(token, "CLOSED");

		provider.setDown(true);
		for (int i = 0; i < 2; i++) {
			assertThatThrownBy(() -> sender.send(message)).isInstanceOf(NotificationException.class);
		}
		expectState(token, "OPEN");

		provider.setDown(false);
		// Longer than the cooldown, so the next send is the test call that closes the breaker.
		Thread.sleep(400);
		sender.send(message);
		expectState(token, "CLOSED");
	}

	@Test
	void aBuyerIsRefused() throws Exception {
		mockMvc.perform(get("/admin/breaker-state").header(HttpHeaders.AUTHORIZATION, bearer(UserRole.BUYER)))
				.andExpect(status().isForbidden());
	}

	private void expectState(String token, String state) throws Exception {
		mockMvc.perform(get("/admin/breaker-state").header(HttpHeaders.AUTHORIZATION, token))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.state").value(state));
	}

	/** The header of a new user of a new tenant. */
	private String bearer(UserRole role) {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		return "Bearer " + tokens.issue(users.save(
				new User(tenant.getId(), UUID.randomUUID() + "@example.com", role)));
	}
}
