package com.allocata.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.charge.Charge;
import com.allocata.core.charge.ChargeRepository;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * {@code GET /ledger/reconciliation} through the whole app, on throwaway Postgres and Redis containers. A
 * charge saved without a ledger transaction is the difference to find. Every test makes its own tenants.
 * All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		// Keep the jobs out of the way: they would post to the ledger and log under these tests.
		"allocata.settlement.initial-delay=1h", "allocata.reconciliation.initial-delay=1h" })
@AutoConfigureMockMvc
@Testcontainers
class ReconciliationEndpointTest {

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
	private ChargeRepository charges;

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
	void aTenantThatAgreesWithItsLedgerGetsAnEmptyList() throws Exception {
		User admin = newUser(newTenant(), UserRole.ADMIN);

		reconciliation(admin)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.ok").value(true))
				.andExpect(jsonPath("$.data.mismatches").isEmpty());
	}

	@Test
	void aDifferenceIsListedWithTheCheckAndTheAmounts() throws Exception {
		Tenant tenant = newTenant();
		User admin = newUser(tenant, UserRole.ADMIN);
		Charge charge = makeChargeWithoutLedger(tenant, 5_000);

		reconciliation(admin)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.ok").value(false))
				.andExpect(jsonPath("$.data.mismatches[?(@.check == 'CASH_BALANCE')].expected").value(5000))
				.andExpect(jsonPath("$.data.mismatches[?(@.check == 'CASH_BALANCE')].actual").value(0))
				.andExpect(jsonPath("$.data.mismatches[?(@.check == 'CHARGE_CASH_ROW')].subjectId")
						.value(charge.getId().toString()));
	}

	@Test
	void anAdminOnlyChecksTheirOwnTenant() throws Exception {
		User admin = newUser(newTenant(), UserRole.ADMIN);
		makeChargeWithoutLedger(newTenant(), 5_000);

		reconciliation(admin)
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.ok").value(true));
	}

	@Test
	void aBuyerAndACallerWithoutATokenAreRefused() throws Exception {
		reconciliation(newUser(newTenant(), UserRole.BUYER))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
		mockMvc.perform(get("/ledger/reconciliation"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
	}

	private ResultActions reconciliation(User caller) throws Exception {
		return mockMvc.perform(get("/ledger/reconciliation")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(caller)));
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private User newUser(Tenant tenant, UserRole role) {
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", role));
	}

	/**
	 * A charge with an order, but with a ledger transaction id that does not exist: the cash balance is 0 and
	 * the charges add up to the amount, so the reconciliation has something to report.
	 */
	private Charge makeChargeWithoutLedger(Tenant tenant, int amountCents) {
		User buyer = newUser(tenant, UserRole.BUYER);
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		event = events.save(event);
		Seat seat = new Seat(tenant.getId(), event.getId(), "S1", amountCents);
		seat.hold();
		seats.save(seat);
		SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
				Instant.now().plus(5, ChronoUnit.MINUTES)));
		Order order = orders.save(new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), amountCents));
		return charges.save(new Charge(tenant.getId(), buyer.getId(), order.getId(), amountCents, UUID.randomUUID(),
				"key-" + UUID.randomUUID()));
	}
}
