package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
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
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.idempotency.IdempotencyKey;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import com.jayway.jsonpath.JsonPath;

/**
 * The payment and balance endpoints from end to end: real requests with a real token, down to
 * throwaway Postgres and Redis containers. Every test makes its own tenant. All data is fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@AutoConfigureMockMvc
@Testcontainers
class ChargeEndpointTest {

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
	private SeatHoldRepository holds;

	@Autowired
	private OrderRepository orders;

	@Test
	void aBuyerPaysOverHttpAndTheOrderIsPaid() throws Exception {
		Tenant tenant = newTenant();
		User buyer = newUser(tenant, UserRole.BUYER);
		Order order = newOrder(tenant, buyer, 5000);

		pay(buyer, order.getId(), "key-1")
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.id").exists())
				.andExpect(jsonPath("$.data.order_id").value(order.getId().toString()))
				.andExpect(jsonPath("$.data.amount_cents").value(5000))
				.andExpect(jsonPath("$.data.created_at").exists())
				.andExpect(jsonPath("$.data.idempotency_key").doesNotExist());

		assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
	}

	@Test
	void aRepeatAnswers200WithTheSameCharge() throws Exception {
		Tenant tenant = newTenant();
		User buyer = newUser(tenant, UserRole.BUYER);
		Order order = newOrder(tenant, buyer, 5000);
		String first = pay(buyer, order.getId(), "key-1").andExpect(status().isCreated()).andReturn()
				.getResponse().getContentAsString();

		pay(buyer, order.getId(), "key-1")
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.id").value(JsonPath.read(first, "$.data.id").toString()));

		balance(newUser(tenant, UserRole.ADMIN))
				.andExpect(jsonPath("$.data.accounts.CASH").value(5000));
	}

	@Test
	void theKeyIsRequired() throws Exception {
		Tenant tenant = newTenant();
		User buyer = newUser(tenant, UserRole.BUYER);
		Order order = newOrder(tenant, buyer, 5000);

		mockMvc.perform(post("/ledger/charges")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(buyer))
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"order_id\":\"" + order.getId() + "\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

		assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
	}

	@Test
	void theOrderIdIsRequired() throws Exception {
		User buyer = newUser(newTenant(), UserRole.BUYER);

		mockMvc.perform(post("/ledger/charges")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(buyer))
				.header(IdempotencyKey.HEADER, "key-1")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
	}

	@Test
	void anOrderOfAnotherBuyerIsNotFound() throws Exception {
		Tenant tenant = newTenant();
		Order order = newOrder(tenant, newUser(tenant, UserRole.BUYER), 5000);

		pay(newUser(tenant, UserRole.BUYER), order.getId(), "key-1")
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

		assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
	}

	@Test
	void anAdminCannotPayAndAnAnonymousCallerIsRefused() throws Exception {
		Tenant tenant = newTenant();
		Order order = newOrder(tenant, newUser(tenant, UserRole.BUYER), 5000);

		pay(newUser(tenant, UserRole.ADMIN), order.getId(), "key-1")
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
		mockMvc.perform(post("/ledger/charges")
				.header(IdempotencyKey.HEADER, "key-1")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"order_id\":\"" + order.getId() + "\"}"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
	}

	@Test
	void anAdminSeesTheMoneyAndTheTotalIsZero() throws Exception {
		Tenant tenant = newTenant();
		User admin = newUser(tenant, UserRole.ADMIN);
		User buyer = newUser(tenant, UserRole.BUYER);
		balance(admin)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.accounts.CASH").value(0))
				.andExpect(jsonPath("$.data.total").value(0));
		pay(buyer, newOrder(tenant, buyer, 5000).getId(), "key-1").andExpect(status().isCreated());
		pay(buyer, newOrder(tenant, buyer, 3000).getId(), "key-2").andExpect(status().isCreated());

		balance(admin)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.accounts.CASH").value(8000))
				.andExpect(jsonPath("$.data.accounts.TICKET_REVENUE").value(-8000))
				.andExpect(jsonPath("$.data.total").value(0));
	}

	@Test
	void anAdminSeesOnlyTheirOwnTenant() throws Exception {
		Tenant tenant = newTenant();
		User buyer = newUser(tenant, UserRole.BUYER);
		pay(buyer, newOrder(tenant, buyer, 5000).getId(), "key-1").andExpect(status().isCreated());

		balance(newUser(newTenant(), UserRole.ADMIN))
				.andExpect(jsonPath("$.data.accounts.CASH").value(0))
				.andExpect(jsonPath("$.data.accounts.TICKET_REVENUE").value(0));
	}

	@Test
	void aBuyerCannotReadTheBalance() throws Exception {
		balance(newUser(newTenant(), UserRole.BUYER))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
		mockMvc.perform(get("/ledger/balance"))
				.andExpect(status().isUnauthorized());
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private User newUser(Tenant tenant, UserRole role) {
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", role));
	}

	/** A pending order for a held seat, with a hold that lasts five more minutes. */
	private Order newOrder(Tenant tenant, User buyer, int priceCents) {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = new Seat(tenant.getId(), event.getId(), "A1", priceCents);
		seat.hold();
		seats.save(seat);
		SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
				Instant.now().plus(5, ChronoUnit.MINUTES)));
		return orders.save(new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), priceCents));
	}

	private ResultActions pay(User user, UUID orderId, String key) throws Exception {
		return mockMvc.perform(post("/ledger/charges")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user))
				.header(IdempotencyKey.HEADER, key)
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"order_id\":\"" + orderId + "\"}"));
	}

	private ResultActions balance(User user) throws Exception {
		return mockMvc.perform(get("/ledger/balance")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(user)));
	}
}
