package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventStatus;
import com.allocata.core.hold.FreeSeatKeys;
import com.allocata.core.hold.HoldKeys;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.HoldStatus;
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

/** Putting an event on sale and closing it, from the request down to Postgres and Redis. All data is fake. */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@AutoConfigureMockMvc
@Testcontainers
class EventSaleTest {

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
	private HoldService holdService;

	@Autowired
	private StringRedisTemplate redis;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Autowired
	private SeatHoldRepository holds;

	@Test
	void aPublishedEventCanBeBoughtFrom() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		Seat seat = newSeat(event, "A1");

		publish(event, token(tenant, UserRole.ADMIN))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.status").value("ON_SALE"));

		assertThat(freeSeats(event)).containsExactly(seat.getId().toString());
		User buyer = users.save(new User(tenant.getId(), "buyer@example.com", UserRole.BUYER));
		CurrentUser user = new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
		assertThat(holdService.hold(user, event.getId(), seat.getId()).getStatus()).isEqualTo(HoldStatus.ACTIVE);
	}

	@Test
	void askingAgainOffersTheSeatsThatRedisLost() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		Seat seat = newSeat(event, "A1");
		String admin = token(tenant, UserRole.ADMIN);
		publish(event, admin).andExpect(status().isOk());
		redis.delete(FreeSeatKeys.forEvent(tenant.getId(), event.getId()));

		publish(event, admin).andExpect(status().isOk());

		assertThat(freeSeats(event)).containsExactly(seat.getId().toString());
	}

	@Test
	void aSeatAddedToAnOnSaleEventIsOffered() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		newSeat(event, "A1");
		String admin = token(tenant, UserRole.ADMIN);
		publish(event, admin).andExpect(status().isOk());

		mockMvc.perform(post("/admin/events/" + event.getId() + "/seats")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + admin)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"label\": \"A2\", \"price_cents\": 5000}"))
				.andExpect(status().isCreated());

		assertThat(freeSeats(event)).hasSize(2);
	}

	@Test
	void anEventWithoutSeatsStaysADraft() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);

		publish(event, token(tenant, UserRole.ADMIN))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

		assertThat(events.findById(event.getId()).orElseThrow().getStatus()).isEqualTo(EventStatus.DRAFT);
	}

	@Test
	void aClosedEventCannotBePublished() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		newSeat(event, "A1");
		event = events.findById(event.getId()).orElseThrow();
		event.putOnSale();
		event.close();
		events.save(event);

		publish(event, token(tenant, UserRole.ADMIN))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("INVALID_STATE_TRANSITION"));
	}

	@Test
	void buyersAndOtherTenantsCannotPublish() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		newSeat(event, "A1");

		publish(event, token(tenant, UserRole.BUYER)).andExpect(status().isForbidden());
		publish(event, token(newTenant(), UserRole.ADMIN)).andExpect(status().isNotFound());
	}

	@Test
	void aClosedEventTakesNoNewHoldsAndLeavesNothingInRedis() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		Seat seat = newSeat(event, "A1");
		String admin = token(tenant, UserRole.ADMIN);
		publish(event, admin).andExpect(status().isOk());

		close(event, admin)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.status").value("CLOSED"));

		assertThat(redis.hasKey(FreeSeatKeys.forEvent(tenant.getId(), event.getId()))).isFalse();
		assertThat(redis.hasKey(HoldKeys.forEvent(tenant.getId(), event.getId()))).isFalse();
		User buyer = users.save(new User(tenant.getId(), "buyer@example.com", UserRole.BUYER));
		CurrentUser user = new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
		assertThatThrownBy(() -> holdService.hold(user, event.getId(), seat.getId()))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.SEATS_SOLD_OUT));
	}

	@Test
	void aHoldThatAlreadyExistsStaysWhenTheEventCloses() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		Seat seat = newSeat(event, "A1");
		String admin = token(tenant, UserRole.ADMIN);
		publish(event, admin).andExpect(status().isOk());
		User buyer = users.save(new User(tenant.getId(), "buyer@example.com", UserRole.BUYER));
		CurrentUser user = new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
		SeatHold hold = holdService.hold(user, event.getId(), seat.getId());

		close(event, admin).andExpect(status().isOk());

		assertThat(holds.findById(hold.getId()).orElseThrow().getStatus()).isEqualTo(HoldStatus.ACTIVE);
	}

	@Test
	void closingAgainRemovesTheRedisSetsAgain() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		newSeat(event, "A1");
		String admin = token(tenant, UserRole.ADMIN);
		publish(event, admin).andExpect(status().isOk());
		close(event, admin).andExpect(status().isOk());
		redis.opsForSet().add(FreeSeatKeys.forEvent(tenant.getId(), event.getId()), "left-over");

		close(event, admin).andExpect(status().isOk());

		assertThat(redis.hasKey(FreeSeatKeys.forEvent(tenant.getId(), event.getId()))).isFalse();
	}

	@Test
	void aDraftCannotBeClosed() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);

		close(event, token(tenant, UserRole.ADMIN))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("INVALID_STATE_TRANSITION"));

		assertThat(events.findById(event.getId()).orElseThrow().getStatus()).isEqualTo(EventStatus.DRAFT);
	}

	@Test
	void buyersAndOtherTenantsCannotClose() throws Exception {
		Tenant tenant = newTenant();
		Event event = newDraft(tenant);
		newSeat(event, "A1");
		publish(event, token(tenant, UserRole.ADMIN)).andExpect(status().isOk());

		close(event, token(tenant, UserRole.BUYER)).andExpect(status().isForbidden());
		close(event, token(newTenant(), UserRole.ADMIN)).andExpect(status().isNotFound());
		assertThat(events.findById(event.getId()).orElseThrow().getStatus()).isEqualTo(EventStatus.ON_SALE);
	}

	// Helpers

	private ResultActions close(Event event, String token) throws Exception {
		return mockMvc.perform(post("/admin/events/" + event.getId() + "/close")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
	}

	private ResultActions publish(Event event, String token) throws Exception {
		return mockMvc.perform(post("/admin/events/" + event.getId() + "/publish")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
	}

	private String token(Tenant tenant, UserRole role) {
		User user = new User(tenant.getId(), "user@example.com", role);
		ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
		return tokens.issue(user);
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private Event newDraft(Tenant tenant) {
		return events.save(new Event(tenant.getId(), "Test Show", "Test Hall",
				Instant.now().plus(30, ChronoUnit.DAYS)));
	}

	private Seat newSeat(Event event, String label) {
		return seats.save(new Seat(event.getTenantId(), event.getId(), label, 5000));
	}

	private Set<String> freeSeats(Event event) {
		return redis.opsForSet().members(FreeSeatKeys.forEvent(event.getTenantId(), event.getId()));
	}
}
