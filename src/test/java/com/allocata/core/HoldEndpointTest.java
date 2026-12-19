package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatKeys;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldKeys;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.idempotency.Idempotency;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.jayway.jsonpath.JsonPath;

/**
 * The hold endpoint from end to end: real requests with a real token, down to throwaway
 * Postgres and Redis containers. Every test makes its own tenant. All data is fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@AutoConfigureMockMvc
@Testcontainers
class HoldEndpointTest {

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
	private StringRedisTemplate redis;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	// A spy behaves like the real repository until a test tells it to fail.
	@MockitoSpyBean
	private SeatHoldRepository holds;

	// Same here: a test can make saving an outbox event fail.
	@MockitoSpyBean
	private OutboxEventRepository outbox;

	@Test
	void buyerHoldsAFreeSeat() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();

		hold(event, seat, buyer)
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.id").exists())
				.andExpect(jsonPath("$.data.seat_id").value(seat.getId().toString()))
				.andExpect(jsonPath("$.data.expires_at").exists());

		assertThat(statusOf(seat)).isEqualTo(SeatStatus.HELD);
		assertThat(holds.findBySeatIdAndStatus(seat.getId(), HoldStatus.ACTIVE))
				.get().extracting(SeatHold::getUserId).isEqualTo(buyer.getId());
		assertThat(freeSeats(event)).isEmpty();
		assertThat(holders(event)).containsExactly(buyer.getId().toString());
	}

	@Test
	void aHoldWritesOneHoldCreatedEventWithIdsOnly() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();

		hold(event, seat, buyer).andExpect(status().isCreated());

		SeatHold saved = holdsOf(tenant).getFirst();
		assertThat(outboxOf(tenant)).singleElement().satisfies(written -> {
			assertThat(written.getEventType()).isEqualTo("HOLD_CREATED");
			assertThat(written.getStatus()).isEqualTo(OutboxStatus.PENDING);
			assertThat(written.getAggregateId()).isEqualTo(saved.getId());
			assertThat((String) JsonPath.read(written.getPayload(), "$.hold_id")).isEqualTo(saved.getId().toString());
			assertThat((String) JsonPath.read(written.getPayload(), "$.seat_id")).isEqualTo(seat.getId().toString());
			assertThat((String) JsonPath.read(written.getPayload(), "$.event_id")).isEqualTo(event.getId().toString());
			assertThat((String) JsonPath.read(written.getPayload(), "$.buyer_id")).isEqualTo(buyer.getId().toString());
			assertThat((String) JsonPath.read(written.getPayload(), "$.expires_at")).isNotBlank();
			// Ids and a time only: nothing that names the buyer.
			assertThat(written.getPayload()).doesNotContain(buyer.getEmail());
		});
	}

	@Test
	void aRefusedHoldWritesNoEvent() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();
		hold(event, seat, newUser(tenant, UserRole.BUYER)).andExpect(status().isCreated());

		hold(event, seat, newUser(tenant, UserRole.BUYER)).andExpect(status().isUnprocessableContent());

		assertThat(outboxOf(tenant)).hasSize(1);
	}

	@Test
	void aFailedHoldSaveWritesNoEvent() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();
		doThrow(new DataAccessResourceFailureException("test failure")).when(holds).save(any(SeatHold.class));

		hold(event, seat, newUser(tenant, UserRole.BUYER)).andExpect(status().isInternalServerError());

		assertThat(outboxOf(tenant)).isEmpty();
	}

	@Test
	void aFailedEventWriteCancelsTheWholeHold() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();
		doThrow(new DataAccessResourceFailureException("test failure")).when(outbox).save(any(OutboxEvent.class));

		hold(event, seat, buyer).andExpect(status().isInternalServerError());

		// The event and the hold go together: no event means no hold, no HELD seat, and the claim is undone.
		assertThat(holdsOf(tenant)).isEmpty();
		assertThat(outboxOf(tenant)).isEmpty();
		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(freeSeats(event)).containsExactly(seat.getId().toString());
		assertThat(holders(event)).isEmpty();

		reset(outbox);
		hold(event, seat, buyer).andExpect(status().isCreated());
		assertThat(outboxOf(tenant)).hasSize(1);
	}

	@Test
	void aTakenSeatIsSoldOut() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();
		hold(event, seat, newUser(tenant, UserRole.BUYER)).andExpect(status().isCreated());

		hold(event, seat, newUser(tenant, UserRole.BUYER))
				.andExpect(status().isUnprocessableContent())
				.andExpect(jsonPath("$.error.code").value("SEATS_SOLD_OUT"));
	}

	@Test
	void aSecondHoldForTheSameEventIsRejected() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat first = newSeat(event, "A1");
		Seat second = newSeat(event, "A2");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();
		hold(event, first, buyer).andExpect(status().isCreated());

		hold(event, second, buyer)
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("HOLD_ALREADY_EXISTS"));

		assertThat(statusOf(second)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(freeSeats(event)).containsExactly(second.getId().toString());
	}

	@Test
	void anAdminCannotHold() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();

		hold(event, seat, newUser(tenant, UserRole.ADMIN))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);
	}

	@Test
	void draftEventsOtherTenantsAndSeatsOfOtherEventsAreSoldOut() throws Exception {
		Tenant tenant = newTenant();
		Event draft = newEvent(tenant, false);
		Seat draftSeat = newSeat(draft, "A1");
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();
		User buyer = newUser(tenant, UserRole.BUYER);

		// Redis decides first and cannot tell these cases from a taken seat, so every one is SEATS_SOLD_OUT.
		hold(draft, draftSeat, buyer).andExpect(status().isUnprocessableContent())
				.andExpect(jsonPath("$.error.code").value("SEATS_SOLD_OUT"));
		hold(event, draftSeat, buyer).andExpect(status().isUnprocessableContent())
				.andExpect(jsonPath("$.error.code").value("SEATS_SOLD_OUT"));

		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(freeSeats(event)).containsExactly(seat.getId().toString());
		assertThat(holders(event)).isEmpty();
		assertThat(holds.findBySeatIdAndStatus(draftSeat.getId(), HoldStatus.ACTIVE)).isEmpty();
	}

	@Test
	void aBuyerOfAnotherTenantCannotTakeASeat() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();
		User stranger = newUser(newTenant(), UserRole.BUYER);

		hold(event, seat, stranger).andExpect(status().isUnprocessableContent())
				.andExpect(jsonPath("$.error.code").value("SEATS_SOLD_OUT"));

		// The seat is still free for the tenant's own buyers, and the stranger holds nothing.
		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(freeSeats(event)).containsExactly(seat.getId().toString());
		assertThat(holders(event)).isEmpty();
		assertThat(holds.findBySeatIdAndStatus(seat.getId(), HoldStatus.ACTIVE)).isEmpty();

		hold(event, seat, newUser(tenant, UserRole.BUYER)).andExpect(status().isCreated());
	}

	@Test
	void aMissingOrBadIdempotencyKeyIsRejectedBeforeAnythingHappens() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();

		hold(event, seat, buyer, null)
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.message").value("Missing header 'Idempotency-Key'"));
		for (String bad : List.of("", "has space", "a".repeat(65))) {
			hold(event, seat, buyer, bad)
					.andExpect(status().isBadRequest())
					.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
		}

		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(holders(event)).isEmpty();
	}

	@Test
	void aKeyThatIsStillInProgressIsRejected() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		User otherBuyer = newUser(tenant, UserRole.BUYER);
		load();
		// Stands for a first request that has not finished: it has no answer yet.
		redis.opsForValue().set(Idempotency.redisKey(tenant.getId(), buyer.getId(), "key-1"),
				"{\"request\":\"POST /events/" + event.getId() + "/holds seat=" + seat.getId() + "\"}");

		hold(event, seat, buyer, "key-1")
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("REQUEST_IN_PROGRESS"));
		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);

		// Keys belong to one user, so the same value from someone else is not blocked.
		hold(event, seat, otherBuyer, "key-1").andExpect(status().isCreated());
	}

	@Test
	void anErrorAnswerIsSavedAndReturnedAgain() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();
		redis.opsForSet().remove(FreeSeatKeys.forEvent(tenant.getId(), event.getId()), seat.getId().toString());
		hold(event, seat, buyer, "key-1").andExpect(status().isUnprocessableContent());

		// The seat is free again, but the same key still means the same action and answer.
		load();
		hold(event, seat, buyer, "key-1")
				.andExpect(status().isUnprocessableContent())
				.andExpect(jsonPath("$.error.code").value("SEATS_SOLD_OUT"));
		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);

		// A new key is a new action.
		hold(event, seat, buyer, "key-2").andExpect(status().isCreated());
	}

	@Test
	void aKeyReusedForAnotherRequestIsRejected() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat first = newSeat(event, "A1");
		Seat second = newSeat(event, "A2");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();
		hold(event, first, buyer, "key-1").andExpect(status().isCreated());

		hold(event, second, buyer, "key-1")
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.message")
						.value("Idempotency-Key was already used for a different request"));

		assertThat(statusOf(second)).isEqualTo(SeatStatus.AVAILABLE);
	}

	@Test
	void aServerErrorIsNotSavedSoARetryWorks() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();
		doThrow(new DataAccessResourceFailureException("test failure")).when(holds).save(any(SeatHold.class));
		hold(event, seat, buyer, "key-1").andExpect(status().isInternalServerError());

		reset(holds);
		hold(event, seat, buyer, "key-1").andExpect(status().isCreated());
	}

	@Test
	void threeIdenticalRequestsCreateOneHoldAndGetTheSameAnswer() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();

		List<Object> answers = new ArrayList<>(3);
		for (int i = 0; i < 3; i++) {
			String body = hold(event, seat, buyer, "key-1")
					.andExpect(status().isCreated())
					.andReturn().getResponse().getContentAsString();
			// Only the data is compared: every request has its own trace id.
			answers.add(JsonPath.read(body, "$.data"));
		}

		assertThat(answers).containsOnly(answers.getFirst());
		assertThat(holdsOf(tenant)).hasSize(1);
		assertThat(outboxOf(tenant)).hasSize(1);
		assertThat(holders(event)).containsExactly(buyer.getId().toString());
	}

	@Test
	void identicalRequestsSentTogetherCreateOneHold() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();

		CountDownLatch go = new CountDownLatch(1);
		List<Future<Integer>> futures = new ArrayList<>(3);
		List<Integer> statuses = new ArrayList<>(3);
		try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
			for (int i = 0; i < 3; i++) {
				futures.add(pool.submit(() -> {
					assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
					return hold(event, seat, buyer, "key-1").andReturn().getResponse().getStatus();
				}));
			}
			go.countDown();
			for (Future<Integer> future : futures) {
				statuses.add(future.get(30, TimeUnit.SECONDS));
			}
		}

		// Timing decides whether a repeat finds the first still running (409) or finished (201).
		assertThat(statuses).contains(201).isSubsetOf(201, 409);
		assertThat(holdsOf(tenant)).hasSize(1);
	}

	@Test
	void aFailedSaveReleasesTheClaim() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		User buyer = newUser(tenant, UserRole.BUYER);
		load();
		doThrow(new DataAccessResourceFailureException("test failure")).when(holds).save(any(SeatHold.class));

		hold(event, seat, buyer)
				.andExpect(status().isInternalServerError())
				.andExpect(jsonPath("$.error.code").value("INTERNAL_ERROR"));

		assertThat(statusOf(seat)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(freeSeats(event)).containsExactly(seat.getId().toString());
		assertThat(holders(event)).isEmpty();
	}

	@Test
	void aSeatTheDatabaseSaysIsTakenIsNotOfferedAgain() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();
		// Make Redis wrong on purpose: the database now says HELD, the free set still has the seat.
		Seat stored = seats.findById(seat.getId()).orElseThrow();
		stored.hold();
		seats.save(stored);

		hold(event, seat, newUser(tenant, UserRole.BUYER)).andExpect(status().isUnprocessableContent());

		assertThat(freeSeats(event)).isEmpty();
		assertThat(holders(event)).isEmpty();
	}

	@Test
	void manyBuyersAskingForOneSeatGiveExactlyOneHold() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		Seat seat = newSeat(event, "A1");
		load();
		int buyers = 20;
		List<User> racers = new ArrayList<>(buyers);
		for (int i = 0; i < buyers; i++) {
			racers.add(newUser(tenant, UserRole.BUYER));
		}

		CountDownLatch go = new CountDownLatch(1);
		List<Future<Integer>> futures = new ArrayList<>(buyers);
		List<Integer> statuses = new ArrayList<>(buyers);
		try (ExecutorService pool = Executors.newFixedThreadPool(buyers)) {
			for (User user : racers) {
				futures.add(pool.submit(() -> {
					assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
					return hold(event, seat, user).andReturn().getResponse().getStatus();
				}));
			}
			// Let all the requests start together.
			go.countDown();
			for (Future<Integer> future : futures) {
				statuses.add(future.get(30, TimeUnit.SECONDS));
			}
		}

		assertThat(statuses).filteredOn(code -> code == 201).hasSize(1);
		assertThat(statuses).filteredOn(code -> code == 422).hasSize(buyers - 1);
		assertThat(holders(event)).hasSize(1);
	}

	// Helpers

	private void load() {
		loader.load();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private User newUser(Tenant tenant, UserRole role) {
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", role));
	}

	private Event newEvent(Tenant tenant, boolean onSale) {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall",
				Instant.now().plus(30, ChronoUnit.DAYS));
		if (onSale) {
			event.putOnSale();
		}
		return events.save(event);
	}

	private Seat newSeat(Event event, String label) {
		return seats.save(new Seat(event.getTenantId(), event.getId(), label, 5000));
	}

	/** Sends a request with a new key, as for a new action. */
	private ResultActions hold(Event event, Seat seat, User user) throws Exception {
		return hold(event, seat, user, UUID.randomUUID().toString());
	}

	/** A null key leaves the header out. */
	private ResultActions hold(Event event, Seat seat, User user, String key) throws Exception {
		MockHttpServletRequestBuilder request = post("/events/" + event.getId() + "/holds")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user))
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"seat_id\": \"" + seat.getId() + "\"}");
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return mockMvc.perform(request);
	}

	private List<OutboxEvent> outboxOf(Tenant tenant) {
		return outbox.findAll().stream().filter(written -> written.getTenantId().equals(tenant.getId())).toList();
	}

	private List<SeatHold> holdsOf(Tenant tenant) {
		return holds.findAll().stream().filter(hold -> hold.getTenantId().equals(tenant.getId())).toList();
	}

	private SeatStatus statusOf(Seat seat) {
		return seats.findById(seat.getId()).orElseThrow().getStatus();
	}

	private Set<String> freeSeats(Event event) {
		return redis.opsForSet().members(FreeSeatKeys.forEvent(event.getTenantId(), event.getId()));
	}

	private Set<String> holders(Event event) {
		return redis.opsForSet().members(HoldKeys.forEvent(event.getTenantId(), event.getId()));
	}
}
