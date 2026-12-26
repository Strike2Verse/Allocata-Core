package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.UnsupportedEncodingException;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.security.TokenService;
import com.allocata.core.telemetry.TelemetryBus;
import com.allocata.core.telemetry.TelemetryEvent;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks {@code GET /telemetry/events} with real tokens, on throwaway Postgres and Redis containers. Events are put
 * on the bus by hand; nothing feeds it from the queue yet. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters" })
@AutoConfigureMockMvc
@Testcontainers
class TelemetryEndpointTest {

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

	private final JsonMapper json = JsonMapper.builder().build();

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TelemetryBus bus;

	@Autowired
	private TokenService tokens;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Test
	void anAdminReceivesAnEventOfTheirTenantWithOnlyFourFields() throws Exception {
		Tenant tenant = newTenant();
		MvcResult stream = connect(tenant);
		String eventId = UUID.randomUUID().toString();

		bus.publish(tenant.getId(), new TelemetryEvent("HOLD_CREATED", eventId, Instant.now(), "fake-correlation-1"));

		assertThat(stream.getResponse().getContentType()).startsWith("text/event-stream");
		assertThat(body(stream)).contains("event:HOLD_CREATED");
		String data = body(stream).lines().filter(line -> line.startsWith("data:")).findFirst().orElseThrow();
		JsonNode sent = json.readTree(data.substring("data:".length()));
		assertThat(sent.propertyNames()).containsExactlyInAnyOrder("type", "event_id", "time", "correlation_id");
		assertThat(sent.path("event_id").asString()).isEqualTo(eventId);
		assertThat(sent.path("correlation_id").asString()).isEqualTo("fake-correlation-1");
	}

	@Test
	void anEventOfAnotherTenantDoesNotArrive() throws Exception {
		Tenant mine = newTenant();
		Tenant other = newTenant();
		MvcResult stream = connect(mine);
		String eventId = UUID.randomUUID().toString();

		bus.publish(other.getId(), new TelemetryEvent("HOLD_CREATED", eventId, Instant.now(), null));

		assertThat(body(stream)).contains("connected").doesNotContain(eventId);
	}

	@Test
	void aBuyerIsRefused() throws Exception {
		User buyer = newUser(newTenant(), UserRole.BUYER);

		mockMvc.perform(get("/telemetry/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(buyer)))
				.andExpect(status().isForbidden());
	}

	@Test
	void aCallerWithoutATokenIsRefused() throws Exception {
		mockMvc.perform(get("/telemetry/events")).andExpect(status().isUnauthorized());
	}

	/** An admin of the tenant opens the stream. The request stays open. */
	private MvcResult connect(Tenant tenant) throws Exception {
		String token = tokens.issue(newUser(tenant, UserRole.ADMIN));
		return mockMvc.perform(get("/telemetry/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk())
				.andExpect(request().asyncStarted())
				.andReturn();
	}

	private static String body(MvcResult stream) throws UnsupportedEncodingException {
		return stream.getResponse().getContentAsString();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private User newUser(Tenant tenant, UserRole role) {
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", role));
	}
}
