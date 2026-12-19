package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import com.allocata.core.hold.FreeSeatKeys;
import com.allocata.core.hold.FreeSeats;
import com.allocata.core.hold.HoldExpirySweeper;
import com.allocata.core.hold.HoldKeys;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.jayway.jsonpath.JsonPath;

/** Checking out and releasing a hold, from the request down to Postgres and Redis. All data is fake. */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.holds.sweep-delay=1h" })
@AutoConfigureMockMvc
@Testcontainers
class CheckoutAndReleaseTest {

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
	private FreeSeats freeSeats;

	@Autowired
	private HoldExpirySweeper sweeper;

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

	@Autowired
	private OrderRepository orders;

	// A spy behaves like the real repository until a test tells it to fail.
	@MockitoSpyBean
	private OutboxEventRepository outbox;

	@Test
	void aHoldBecomesAPendingOrderAtTheSeatPrice() throws Exception {
		Setup setup = newSetup();

		checkout(setup.buyer, setup.hold.getId(), "key-1")
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.status").value("PENDING"))
				.andExpect(jsonPath("$.data.price_cents").value(5000))
				.andExpect(jsonPath("$.data.hold_id").value(setup.hold.getId().toString()))
				.andExpect(jsonPath("$.data.seat_id").value(setup.seat.getId().toString()));

		assertThat(orders.findByHoldId(setup.hold.getId())).get()
				.satisfies(order -> assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING));
		// Nothing is paid, so the hold and the seat are as before.
		assertThat(holds.findById(setup.hold.getId()).orElseThrow().getStatus()).isEqualTo(HoldStatus.ACTIVE);
		assertThat(seats.findById(setup.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.HELD);
	}

	@Test
	void askingAgainForTheSameHoldReturnsTheSameOrder() throws Exception {
		Setup setup = newSetup();

		String first = checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated())
				.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
		String second = checkout(setup.buyer, setup.hold.getId(), "key-2").andExpect(status().isCreated())
				.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

		assertThat(JsonPath.<String>read(second, "$.data.id")).isEqualTo(JsonPath.<String>read(first, "$.data.id"));
		// The database is shared by the tests of this class, so only the orders of this hold are counted.
		assertThat(orders.findAll()).filteredOn(order -> order.getHoldId().equals(setup.hold.getId())).hasSize(1);
	}

	@Test
	void checkoutWritesOneOrderCreatedEventWithIdsAndThePrice() throws Exception {
		Setup setup = newSetup();

		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated());

		UUID orderId = orders.findByHoldId(setup.hold.getId()).orElseThrow().getId();
		assertThat(eventsOfType(setup, "ORDER_CREATED")).singleElement().satisfies(written -> {
			assertThat(written.getAggregateId()).isEqualTo(orderId);
			assertThat(written.getStatus()).isEqualTo(OutboxStatus.PENDING);
			assertThat(written.getPayload()).contains(orderId.toString(), setup.hold.getId().toString(),
					setup.seat.getId().toString(), setup.buyer.getId().toString(), "5000");
			// Ids and the price only: nothing that names the buyer.
			assertThat(written.getPayload()).doesNotContain(setup.buyer.getEmail());
		});
	}

	@Test
	void askingAgainForTheSameHoldWritesNoSecondEvent() throws Exception {
		Setup setup = newSetup();

		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated());
		checkout(setup.buyer, setup.hold.getId(), "key-2").andExpect(status().isCreated());

		assertThat(eventsOfType(setup, "ORDER_CREATED")).hasSize(1);
	}

	@Test
	void requestsSentTogetherForTheSameHoldWriteOneOrderAndOneEvent() throws Exception {
		Setup setup = newSetup();
		CountDownLatch go = new CountDownLatch(1);
		List<Future<Integer>> futures = new ArrayList<>();
		List<Integer> statuses = new ArrayList<>();
		try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
			for (int i = 0; i < 4; i++) {
				String key = "key-" + i;
				futures.add(pool.submit(() -> {
					assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
					return checkout(setup.buyer, setup.hold.getId(), key).andReturn().getResponse().getStatus();
				}));
			}
			go.countDown();
			for (Future<Integer> future : futures) {
				statuses.add(future.get(30, TimeUnit.SECONDS));
			}
		}

		// The one that loses is rolled back before it writes an event, and gets the order that exists.
		assertThat(statuses).containsOnly(201);
		assertThat(orders.findAll()).filteredOn(order -> order.getHoldId().equals(setup.hold.getId())).hasSize(1);
		assertThat(eventsOfType(setup, "ORDER_CREATED")).hasSize(1);
	}

	@Test
	void aFailedEventWriteLeavesNoOrder() throws Exception {
		Setup setup = newSetup();
		doThrow(new DataAccessResourceFailureException("test failure")).when(outbox).save(any(OutboxEvent.class));

		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isInternalServerError());

		// The order and its event go together: no event means no order.
		assertThat(orders.findByHoldId(setup.hold.getId())).isEmpty();
		assertThat(eventsOfType(setup, "ORDER_CREATED")).isEmpty();

		reset(outbox);
		checkout(setup.buyer, setup.hold.getId(), "key-2").andExpect(status().isCreated());
		assertThat(eventsOfType(setup, "ORDER_CREATED")).hasSize(1);
	}

	@Test
	void theWholeFlowLeavesTheEventsInOrder() throws Exception {
		Setup setup = newSetup();

		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated());
		release(setup.buyer, setup.hold.getId()).andExpect(status().isOk());

		assertThat(typesInOrder(setup)).containsExactly("HOLD_CREATED", "ORDER_CREATED", "HOLD_RELEASED", "ORDER_CANCELLED");
	}

	@Test
	void anOverdueHoldCannotBeCheckedOut() throws Exception {
		Setup setup = newSetup();
		SeatHold hold = holds.findById(setup.hold.getId()).orElseThrow();
		ReflectionTestUtils.setField(hold, "expiresAt", Instant.now().minus(1, ChronoUnit.MINUTES));
		holds.save(hold);

		checkout(setup.buyer, setup.hold.getId(), "key-1")
				.andExpect(status().isGone())
				.andExpect(jsonPath("$.error.code").value("HOLD_EXPIRED"));

		assertThat(orders.findByHoldId(setup.hold.getId())).isEmpty();
	}

	@Test
	void anotherBuyersHoldIsNotFound() throws Exception {
		Setup setup = newSetup();
		User other = users.save(new User(setup.tenant.getId(), "other@example.com", UserRole.BUYER));

		checkout(other, setup.hold.getId(), "key-1")
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
		checkout(setup.buyer, UUID.randomUUID(), "key-2").andExpect(status().isNotFound());
	}

	@Test
	void aClosedEventTakesNoOrders() throws Exception {
		Setup setup = newSetup();
		Event event = events.findById(setup.seat.getEventId()).orElseThrow();
		event.close();
		events.save(event);

		checkout(setup.buyer, setup.hold.getId(), "key-1")
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("INVALID_STATE_TRANSITION"));

		assertThat(orders.findByHoldId(setup.hold.getId())).isEmpty();
	}

	@Test
	void adminsCannotCheckOut() throws Exception {
		Setup setup = newSetup();
		User admin = users.save(new User(setup.tenant.getId(), "admin@example.com", UserRole.ADMIN));

		checkout(admin, setup.hold.getId(), "key-1").andExpect(status().isForbidden());
	}

	@Test
	void releasingAHoldCancelsItsOrderAndLetsAnotherBuyerTakeTheSeat() throws Exception {
		Setup setup = newSetup();
		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated());

		release(setup.buyer, setup.hold.getId())
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.status").value("RELEASED"));

		assertThat(orders.findByHoldId(setup.hold.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
		assertThat(seats.findById(setup.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(redis.opsForSet().members(FreeSeatKeys.forEvent(setup.tenant.getId(), setup.seat.getEventId())))
				.contains(setup.seat.getId().toString());
		assertThat(redis.opsForSet().members(HoldKeys.forEvent(setup.tenant.getId(), setup.seat.getEventId())))
				.doesNotContain(setup.buyer.getId().toString());

		User other = users.save(new User(setup.tenant.getId(), "other@example.com", UserRole.BUYER));
		SeatHold taken = holdService.hold(new CurrentUser(other.getId(), setup.tenant.getId(), UserRole.BUYER),
				setup.seat.getEventId(), setup.seat.getId());
		assertThat(taken.getStatus()).isEqualTo(HoldStatus.ACTIVE);
	}

	@Test
	void releasingAHoldWithAnOrderWritesBothEvents() throws Exception {
		Setup setup = newSetup();
		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated());
		UUID orderId = orders.findByHoldId(setup.hold.getId()).orElseThrow().getId();

		release(setup.buyer, setup.hold.getId()).andExpect(status().isOk());

		assertThat(eventsOfType(setup, "HOLD_RELEASED")).singleElement()
				.satisfies(written -> assertThat(written.getAggregateId()).isEqualTo(setup.hold.getId()));
		assertThat(eventsOfType(setup, "ORDER_CANCELLED")).singleElement().satisfies(written -> {
			assertThat(written.getAggregateId()).isEqualTo(orderId);
			assertThat(written.getPayload()).contains(orderId.toString(), "HOLD_RELEASED");
		});
	}

	@Test
	void releasingAHoldWithNoOrderWritesOnlyTheHoldEvent() throws Exception {
		Setup setup = newSetup();

		release(setup.buyer, setup.hold.getId()).andExpect(status().isOk());

		assertThat(eventsOfType(setup, "HOLD_RELEASED")).hasSize(1);
		assertThat(eventsOfType(setup, "ORDER_CANCELLED")).isEmpty();
	}

	@Test
	void releasingTwiceWritesOneEvent() throws Exception {
		Setup setup = newSetup();

		release(setup.buyer, setup.hold.getId()).andExpect(status().isOk());
		release(setup.buyer, setup.hold.getId()).andExpect(status().isOk());

		assertThat(eventsOfType(setup, "HOLD_RELEASED")).hasSize(1);
	}

	@Test
	void aFailedEventWriteKeepsTheHoldAndItsOrder() throws Exception {
		Setup setup = newSetup();
		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated());
		doThrow(new DataAccessResourceFailureException("test failure")).when(outbox).save(any(OutboxEvent.class));

		release(setup.buyer, setup.hold.getId()).andExpect(status().isInternalServerError());

		// The event and the changes go together: no event means nothing changed.
		assertThat(holds.findById(setup.hold.getId()).orElseThrow().getStatus()).isEqualTo(HoldStatus.ACTIVE);
		assertThat(seats.findById(setup.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.HELD);
		assertThat(orders.findByHoldId(setup.hold.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
		assertThat(eventsOfType(setup, "HOLD_RELEASED")).isEmpty();
	}

	@Test
	void releasingTwiceChangesNothingTheSecondTime() throws Exception {
		Setup setup = newSetup();
		release(setup.buyer, setup.hold.getId()).andExpect(status().isOk());
		User other = users.save(new User(setup.tenant.getId(), "other@example.com", UserRole.BUYER));
		holdService.hold(new CurrentUser(other.getId(), setup.tenant.getId(), UserRole.BUYER),
				setup.seat.getEventId(), setup.seat.getId());

		release(setup.buyer, setup.hold.getId())
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.status").value("RELEASED"));

		// The seat belongs to the other buyer now, so the second release must not free it.
		assertThat(seats.findById(setup.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.HELD);
	}

	@Test
	void anExpiredHoldCannotBeReleased() throws Exception {
		Setup setup = newSetup();
		SeatHold hold = holds.findById(setup.hold.getId()).orElseThrow();
		hold.expire();
		holds.save(hold);

		release(setup.buyer, setup.hold.getId())
				.andExpect(status().isGone())
				.andExpect(jsonPath("$.error.code").value("HOLD_EXPIRED"));
	}

	@Test
	void onlyTheBuyerOfAHoldCanReleaseIt() throws Exception {
		Setup setup = newSetup();
		User other = users.save(new User(setup.tenant.getId(), "other@example.com", UserRole.BUYER));
		User admin = users.save(new User(setup.tenant.getId(), "admin@example.com", UserRole.ADMIN));

		release(other, setup.hold.getId()).andExpect(status().isNotFound());
		release(admin, setup.hold.getId()).andExpect(status().isForbidden());
		release(setup.buyer, UUID.randomUUID()).andExpect(status().isNotFound());
		assertThat(holds.findById(setup.hold.getId()).orElseThrow().getStatus()).isEqualTo(HoldStatus.ACTIVE);
	}

	@Test
	void theWholeFlowEndsWithAnotherBuyerTakingTheSeatOfAnUnpaidOrder() throws Exception {
		// A buyer holds a seat and checks out, but never pays.
		Setup setup = newSetup();
		checkout(setup.buyer, setup.hold.getId(), "key-1").andExpect(status().isCreated());
		User other = users.save(new User(setup.tenant.getId(), "other@example.com", UserRole.BUYER));
		CurrentUser otherUser = new CurrentUser(other.getId(), setup.tenant.getId(), UserRole.BUYER);
		UUID eventId = setup.seat.getEventId();

		// While the hold lasts, the seat is taken.
		assertThatThrownBy(() -> holdService.hold(otherUser, eventId, setup.seat.getId()))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.SEATS_SOLD_OUT));

		// The time runs out and the sweep runs.
		SeatHold hold = holds.findById(setup.hold.getId()).orElseThrow();
		ReflectionTestUtils.setField(hold, "expiresAt", Instant.now().minus(1, ChronoUnit.MINUTES));
		holds.save(hold);
		sweeper.sweep();

		// Everything is undone, in the database and in Redis.
		assertThat(holds.findById(setup.hold.getId()).orElseThrow().getStatus()).isEqualTo(HoldStatus.EXPIRED);
		assertThat(orders.findByHoldId(setup.hold.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
		assertThat(seats.findById(setup.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(redis.opsForSet().members(FreeSeatKeys.forEvent(setup.tenant.getId(), eventId)))
				.contains(setup.seat.getId().toString());
		assertThat(redis.opsForSet().members(HoldKeys.forEvent(setup.tenant.getId(), eventId)))
				.doesNotContain(setup.buyer.getId().toString());

		// The expired buyer cannot check out any more, and the other buyer gets the seat.
		checkout(setup.buyer, setup.hold.getId(), "key-2").andExpect(status().isGone());
		SeatHold taken = holdService.hold(otherUser, eventId, setup.seat.getId());
		assertThat(taken.getStatus()).isEqualTo(HoldStatus.ACTIVE);
		checkout(other, taken.getId(), "key-3").andExpect(status().isCreated());
	}

	// Helpers

	/** The event types of this setup's tenant, oldest first. */
	private List<String> typesInOrder(Setup setup) {
		return outbox.findAll().stream().filter(written -> written.getTenantId().equals(setup.tenant.getId()))
				.sorted(Comparator.comparing(OutboxEvent::getCreatedAt)).map(OutboxEvent::getEventType).toList();
	}

	/** The outbox events of this setup's tenant with one type. */
	private List<OutboxEvent> eventsOfType(Setup setup, String type) {
		return outbox.findAll().stream()
				.filter(written -> written.getTenantId().equals(setup.tenant.getId()) && written.getEventType().equals(type))
				.toList();
	}

	private ResultActions release(User user, UUID holdId) throws Exception {
		return mockMvc.perform(post("/holds/" + holdId + "/release")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user)));
	}

	/** A buyer with an active hold on a seat of an on-sale event, in a new tenant. */
	private record Setup(Tenant tenant, User buyer, Seat seat, SeatHold hold) {
	}

	private Setup newSetup() {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		User buyer = users.save(new User(tenant.getId(), "buyer@example.com", UserRole.BUYER));
		// The seat is offered in Redis the same way as when an event is published.
		freeSeats.offer(tenant.getId(), event.getId(), List.of(seat.getId()));
		SeatHold hold = holdService.hold(new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER),
				event.getId(), seat.getId());
		return new Setup(tenant, buyer, seat, hold);
	}

	private ResultActions checkout(User user, UUID holdId, String key) throws Exception {
		return mockMvc.perform(post("/orders")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user))
				.header("Idempotency-Key", key + "-" + user.getId())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"hold_id\": \"" + holdId + "\"}"));
	}
}
