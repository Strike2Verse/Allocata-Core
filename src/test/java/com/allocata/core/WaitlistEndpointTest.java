package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldReleaseService;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.allocata.core.waitlist.WaitlistEntryRepository;
import com.allocata.core.waitlist.WaitlistPromotionService;

/**
 * The join endpoint from end to end: real requests with a real token, down to throwaway
 * Postgres and Redis containers. Every test makes its own tenant. All data is fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@AutoConfigureMockMvc
@Testcontainers
class WaitlistEndpointTest {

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

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Autowired
	private WaitlistEntryRepository entries;

	@Autowired
	private HoldService holdService;

	@Autowired
	private HoldReleaseService releaseService;

	@Autowired
	private WaitlistPromotionService promotion;

	@Autowired
	private SeatHoldRepository holds;

	@Autowired
	private FreeSeatLoader loader;

	// Promotion and cancelling are not built yet, so tests change the status with plain SQL.
	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void aBuyerJoinsASoldOutEventAndGetsPlaceOne() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		User buyer = newUser(tenant, UserRole.BUYER);

		join(event, buyer)
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.id").exists())
				.andExpect(jsonPath("$.data.event_id").value(event.getId().toString()))
				.andExpect(jsonPath("$.data.position").value(1))
				.andExpect(jsonPath("$.data.status").value("WAITING"));
	}

	@Test
	void joiningAgainAnswers200WithTheSameEntryAndPlace() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		User first = newUser(tenant, UserRole.BUYER);
		User second = newUser(tenant, UserRole.BUYER);
		join(event, first).andExpect(status().isCreated());
		join(event, second).andExpect(status().isCreated()).andExpect(jsonPath("$.data.position").value(2));

		join(event, second)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.position").value(2));

		assertThat(entries.findByEventIdAndUserId(event.getId(), second.getId())).isPresent();
		assertThat(entries.findAll().stream().filter(entry -> entry.getEventId().equals(event.getId())))
				.hasSize(2);
	}

	@Test
	void aBuyerCannotJoinWhileASeatIsFree() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));

		join(event, newUser(tenant, UserRole.BUYER))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("SEATS_AVAILABLE"));
	}

	@Test
	void anAdminCannotJoin() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);

		join(event, newUser(tenant, UserRole.ADMIN))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
	}

	@Test
	void joiningWithoutALoginIsRefused() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);

		mockMvc.perform(post("/events/" + event.getId() + "/waitlist"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
	}

	@Test
	void anEventOfAnotherTenantIsNotFound() throws Exception {
		Event event = soldOutEvent(newTenant());
		User outsider = newUser(newTenant(), UserRole.BUYER);

		join(event, outsider)
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

		assertThat(entries.findByEventIdAndUserId(event.getId(), outsider.getId())).isEmpty();
	}

	@Test
	void aWaitingBuyerSeesTheirPlace() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		User first = newUser(tenant, UserRole.BUYER);
		User second = newUser(tenant, UserRole.BUYER);
		join(event, first).andExpect(status().isCreated());
		join(event, second).andExpect(status().isCreated());

		place(event, second)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.event_id").value(event.getId().toString()))
				.andExpect(jsonPath("$.data.position").value(2))
				.andExpect(jsonPath("$.data.status").value("WAITING"))
				.andExpect(jsonPath("$.data.hold_id").doesNotExist())
				.andExpect(jsonPath("$.data.expires_at").doesNotExist());
	}

	@Test
	void aBuyerWhoNeverJoinedIsNotFound() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);

		place(event, newUser(tenant, UserRole.BUYER))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
	}

	@Test
	void aPromotedBuyerSeesItAndACancelledBuyerIsNotOnTheList() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		User promoted = newUser(tenant, UserRole.BUYER);
		User cancelled = newUser(tenant, UserRole.BUYER);
		User waiting = newUser(tenant, UserRole.BUYER);
		join(event, promoted).andExpect(status().isCreated());
		join(event, cancelled).andExpect(status().isCreated());
		join(event, waiting).andExpect(status().isCreated()).andExpect(jsonPath("$.data.position").value(3));
		setStatus(event, promoted, "PROMOTED");
		setStatus(event, cancelled, "CANCELLED");

		// A promoted buyer is told so, and has no place because they left the line.
		place(event, promoted)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.status").value("PROMOTED"))
				.andExpect(jsonPath("$.data.event_id").value(event.getId().toString()))
				.andExpect(jsonPath("$.data.position").doesNotExist())
				// The status was changed with SQL, so there is no hold to show.
				.andExpect(jsonPath("$.data.hold_id").doesNotExist());
		place(event, cancelled).andExpect(status().isNotFound());
		// The two who left no longer stand in front of the buyer who is still waiting.
		place(event, waiting).andExpect(status().isOk()).andExpect(jsonPath("$.data.position").value(1));
	}

	@Test
	void aPromotedBuyerSeesTheHoldAndCanCheckOutWithIt() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		User holder = newUser(tenant, UserRole.BUYER);
		User waiting = newUser(tenant, UserRole.BUYER);
		SeatHold first = holdService.hold(asCurrent(holder), event.getId(), seat.getId());
		join(event, waiting).andExpect(status().isCreated());
		releaseService.release(asCurrent(holder), first.getId());
		promotion.promoteNext(tenant.getId(), event.getId(), seat.getId());
		SeatHold promotedHold = holds.findActiveByBuyerAndEvent(tenant.getId(), event.getId(), waiting.getId()).get(0);

		// The buyer is told the status, the hold and when it ends, and has no place in the line.
		place(event, waiting)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.status").value("PROMOTED"))
				.andExpect(jsonPath("$.data.hold_id").value(promotedHold.getId().toString()))
				.andExpect(jsonPath("$.data.expires_at").exists())
				.andExpect(jsonPath("$.data.position").doesNotExist());

		// The hold is a real hold, so the buyer pays with the ordinary checkout.
		mockMvc.perform(post("/orders")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(waiting))
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"hold_id\": \"" + promotedHold.getId() + "\"}"))
				.andExpect(status().isCreated());
	}

	@Test
	void aBuyerWhoMissedTheClaimWindowSeesExpired() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		User late = newUser(tenant, UserRole.BUYER);
		join(event, late).andExpect(status().isCreated());
		setStatus(event, late, "EXPIRED");

		place(event, late)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.status").value("EXPIRED"))
				.andExpect(jsonPath("$.data.position").doesNotExist())
				.andExpect(jsonPath("$.data.hold_id").doesNotExist());
		// Joining again is not allowed once the entry is no longer WAITING.
		join(event, late)
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("INVALID_STATE_TRANSITION"));
	}

	@Test
	void anAdminCannotAskForAPlace() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);

		place(event, newUser(tenant, UserRole.ADMIN))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
	}

	@Test
	void askingForAPlaceWithoutALoginIsRefused() throws Exception {
		Event event = soldOutEvent(newTenant());

		mockMvc.perform(get("/events/" + event.getId() + "/waitlist/me"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
	}

	@Test
	void anEventOfAnotherTenantIsNotFoundForThePlaceToo() throws Exception {
		Event event = soldOutEvent(newTenant());

		place(event, newUser(newTenant(), UserRole.BUYER))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private User newUser(Tenant tenant, UserRole role) {
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", role));
	}

	/** An event on sale whose two seats are both held, so no seat is free. */
	private Event soldOutEvent(Tenant tenant) {
		Event event = newEvent(tenant);
		for (String label : List.of("A1", "A2")) {
			Seat seat = new Seat(tenant.getId(), event.getId(), label, 5000);
			seat.hold();
			seats.save(seat);
		}
		return event;
	}

	private Event newEvent(Tenant tenant) {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall",
				Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return events.save(event);
	}

	private ResultActions join(Event event, User user) throws Exception {
		return mockMvc.perform(post("/events/" + event.getId() + "/waitlist")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user)));
	}

	private ResultActions place(Event event, User user) throws Exception {
		return mockMvc.perform(get("/events/" + event.getId() + "/waitlist/me")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user)));
	}

	private void setStatus(Event event, User user, String status) {
		jdbc.update("update waitlist_entries set status = ? where event_id = ? and user_id = ?",
				status, event.getId(), user.getId());
	}

	private CurrentUser asCurrent(User user) {
		return new CurrentUser(user.getId(), user.getTenantId(), user.getRole());
	}
}
