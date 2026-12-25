package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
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
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.settlement.SettlementJob;
import com.allocata.core.settlement.SettlementRepository;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The settlement job on its own schedule, on throwaway Postgres and Redis containers. The job is set to
 * start after one second and to run every second, with a fee of 10 percent, so a test only has to make
 * charges of past days and wait. Every test makes its own tenant. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.settlement.initial-delay=1s", "allocata.settlement.delay=1s",
		"allocata.settlement.fee-percent=10" })
@AutoConfigureMockMvc
@Testcontainers
class SettlementJobTest {

	private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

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
	private SettlementRepository settlements;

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

	private final Logger jobLog = (Logger) LoggerFactory.getLogger(SettlementJob.class);
	private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

	@BeforeEach
	void listenToTheJobLog() {
		logs.start();
		jobLog.addAppender(logs);
	}

	@AfterEach
	void stopListening() {
		jobLog.detachAppender(logs);
	}

	@Test
	void theJobSettlesTheDaysThatAreOverOnItsOwnWithTheConfiguredPercent() {
		Shop shop = newShop();
		shop.charge(10_000, at(TODAY.minusDays(3), 9));
		shop.charge(20_000, at(TODAY.minusDays(2), 9));
		shop.charge(30_000, Instant.now());

		waitForSettlements(shop, 2);

		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), TODAY.minusDays(3)))
				.hasValueSatisfying(s -> {
					assertThat(s.getFeeCents()).isEqualTo(1000);
					assertThat(s.getFeePercent()).isEqualTo(10);
				});
		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), TODAY.minusDays(2)))
				.hasValueSatisfying(s -> assertThat(s.getFeeCents()).isEqualTo(2000));
		// Today is not over, so it is not settled.
		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), TODAY)).isEmpty();
	}

	@Test
	void theJobLogsCountsAndNoData() {
		Shop shop = newShop();
		shop.charge(12_345, at(TODAY.minusDays(2), 9));

		waitForSettlements(shop, 1);

		Awaitility.await().atMost(Duration.ofSeconds(20))
				.until(() -> logs.list.stream().anyMatch(e -> e.getFormattedMessage().startsWith("Settled ")));
		assertThat(logs.list).allSatisfy(e -> {
			assertThat(e.getFormattedMessage()).doesNotContain(shop.tenant.getId().toString());
			assertThat(e.getFormattedMessage()).doesNotContain("12345").doesNotContain("1234");
		});
	}

	@Test
	void anAdminSeesThePlatformFeeInTheBalance() throws Exception {
		Shop shop = newShop();
		User admin = users.save(new User(shop.tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.ADMIN));
		shop.charge(10_000, at(TODAY.minusDays(2), 9));
		waitForSettlements(shop, 1);

		mockMvc.perform(get("/ledger/balance").header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(admin)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.accounts.PLATFORM_FEE").value(-1000))
				.andExpect(jsonPath("$.data.accounts.TICKET_REVENUE").value(1000))
				.andExpect(jsonPath("$.data.total").value(0));
	}

	private void waitForSettlements(Shop shop, int count) {
		Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(
				settlements.findAll().stream().filter(s -> s.getTenantId().equals(shop.tenant.getId())))
				.hasSize(count));
	}

	/** A moment of a day in UTC, on the hour. */
	private static Instant at(LocalDate day, int hour) {
		return day.atStartOfDay(ZoneOffset.UTC).plusHours(hour).toInstant();
	}

	/** A tenant with one buyer and one event, where charges can be made at any moment. */
	private Shop newShop() {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User buyer = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return new Shop(tenant, buyer, events.save(event));
	}

	private final class Shop {
		final Tenant tenant;
		final User buyer;
		final Event event;
		int seatNumber;

		Shop(Tenant tenant, User buyer, Event event) {
			this.tenant = tenant;
			this.buyer = buyer;
			this.event = event;
		}

		/** A charge of the given amount, saved as made at the given moment, with an order of its own. */
		void charge(int amountCents, Instant madeAt) {
			Seat seat = new Seat(tenant.getId(), event.getId(), "S" + seatNumber++, amountCents);
			seat.hold();
			seats.save(seat);
			SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
					Instant.now().plus(5, ChronoUnit.MINUTES)));
			Order order = orders.save(new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), amountCents));
			// The ledger id is only a label here: these tests are about the job, not about the payment.
			Charge charge = new Charge(tenant.getId(), buyer.getId(), order.getId(), amountCents, UUID.randomUUID(),
					"key-" + UUID.randomUUID());
			ReflectionTestUtils.setField(charge, "createdAt", madeAt);
			charges.save(charge);
		}
	}
}
