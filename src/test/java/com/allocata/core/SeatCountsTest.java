package com.allocata.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Checks {@code GET /admin/seat-counts} with real requests, on throwaway Postgres and Redis containers. Every test
 * makes its own tenants. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.holds.sweep-delay=1h" })
@AutoConfigureMockMvc
@Testcontainers
class SeatCountsTest {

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
	private FreeSeatLoader loader;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Test
	void theNumbersFollowAHoldAndAnotherTenantIsNotCounted() throws Exception {
		Tenant tenant = newTenant();
		Tenant other = newTenant();
		Event onSale = newEvent(tenant, true);
		Seat first = newSeat(onSale, "A1");
		newSeat(onSale, "A2");
		newSeat(onSale, "A3");
		// Seats of a draft event cannot be held, so they are not free seats.
		newSeat(newEvent(tenant, false), "B1");
		newSeat(newEvent(other, true), "C1");
		loader.load();

		expectCounts(tenant, 3, 0);
		expectCounts(other, 1, 0);

		mockMvc.perform(post("/events/" + onSale.getId() + "/holds")
				.header(HttpHeaders.AUTHORIZATION, bearer(tenant, UserRole.BUYER))
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"seat_id\": \"" + first.getId() + "\"}"))
				.andExpect(status().isCreated());

		expectCounts(tenant, 2, 1);
		expectCounts(other, 1, 0);
	}

	@Test
	void aBuyerIsRefused() throws Exception {
		mockMvc.perform(get("/admin/seat-counts")
				.header(HttpHeaders.AUTHORIZATION, bearer(newTenant(), UserRole.BUYER)))
				.andExpect(status().isForbidden());
	}

	/** Asks as an admin of the tenant and checks both numbers. */
	private void expectCounts(Tenant tenant, int freeSeats, int activeHolds) throws Exception {
		mockMvc.perform(get("/admin/seat-counts").header(HttpHeaders.AUTHORIZATION, bearer(tenant, UserRole.ADMIN)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.free_seats").value(freeSeats))
				.andExpect(jsonPath("$.data.active_holds").value(activeHolds));
	}

	/** The header of a new user of the tenant. */
	private String bearer(Tenant tenant, UserRole role) {
		return "Bearer " + tokens.issue(users.save(
				new User(tenant.getId(), UUID.randomUUID() + "@example.com", role)));
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private Event newEvent(Tenant tenant, boolean onSale) {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		if (onSale) {
			event.putOnSale();
		}
		return events.save(event);
	}

	private Seat newSeat(Event event, String label) {
		return seats.save(new Seat(event.getTenantId(), event.getId(), label, 5000));
	}
}
