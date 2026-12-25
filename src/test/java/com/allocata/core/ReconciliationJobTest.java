package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import com.allocata.core.reconciliation.ReconciliationJob;
import com.allocata.core.reconciliation.ReconciliationProperties;
import com.allocata.core.reconciliation.ReconciliationService;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * The reconciliation job on its own schedule, on throwaway Postgres and Redis containers. The job is set to
 * start after one second and to run every second. A charge that has no ledger transaction is the
 * difference to find: it is saved straight to the table, like the charges in the settlement job test. Every test makes
 * its own tenants. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.reconciliation.initial-delay=1s", "allocata.reconciliation.delay=1s",
		// Keep the settlement job out of the way: it would post to the ledger under these tests.
		"allocata.settlement.initial-delay=1h" })
@Testcontainers
class ReconciliationJobTest {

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

	@MockitoSpyBean
	private ReconciliationService reconciliation;

	/** Keeps the lines in a list that the job thread can add to while the test reads it. */
	private static final class Lines extends AppenderBase<ILoggingEvent> {
		final List<String> messages = new CopyOnWriteArrayList<>();

		@Override
		protected void append(ILoggingEvent event) {
			messages.add(event.getFormattedMessage());
		}
	}

	private final Logger jobLog = (Logger) LoggerFactory.getLogger(ReconciliationJob.class);
	private final Lines lines = new Lines();

	@BeforeEach
	void listenToTheJobLog() {
		lines.start();
		jobLog.addAppender(lines);
	}

	@AfterEach
	void stopListening() {
		jobLog.detachAppender(lines);
	}

	@Test
	void theJobLogsEachDifferenceWithTheTenantTheCheckAndTheAmounts() {
		Tenant broken = newTenant();
		makeChargeWithoutLedger(broken, 5_000);

		awaitLine("Reconciliation mismatch: tenant=" + broken.getId() + " check=CASH_BALANCE subject=null "
				+ "expected=5000 actual=0");
		awaitLine("Reconciliation mismatch: tenant=" + broken.getId() + " check=CHARGE_CASH_ROW");
		awaitLine("Reconciliation checked ");
	}

	@Test
	void aTenantThatAgreesWithItsLedgerIsNotMentioned() {
		Tenant clean = newTenant();
		Tenant broken = newTenant();
		makeChargeWithoutLedger(broken, 5_000);

		awaitLine("Reconciliation mismatch: tenant=" + broken.getId());
		// Wait for a whole run that started after the difference was seen, so the clean tenant was checked too.
		long summaries = count("Reconciliation checked ");
		Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> count("Reconciliation checked ") > summaries);

		assertThat(lines.messages).noneMatch(m -> m.contains(clean.getId().toString()));
	}

	@Test
	void oneTenantThatCannotBeCheckedDoesNotStopTheOthers() {
		// Until the answer below knows which tenant may be checked, every check fails.
		AtomicReference<UUID> allowed = new AtomicReference<>();
		doAnswer(call -> {
			if (call.getArgument(0).equals(allowed.get())) {
				return call.callRealMethod();
			}
			throw new IllegalStateException("test failure");
		}).when(reconciliation).check(org.mockito.ArgumentMatchers.any(UUID.class));

		Tenant failing = newTenant();
		Tenant broken = newTenant();
		makeChargeWithoutLedger(broken, 7_000);
		allowed.set(broken.getId());

		awaitLine("Reconciliation could not check tenant=" + failing.getId());
		awaitLine("Reconciliation mismatch: tenant=" + broken.getId() + " check=CASH_BALANCE subject=null "
				+ "expected=7000 actual=0");
		// The summary of a run counts the tenants that failed, and says so.
		awaitLine("Reconciliation checked 1 tenants: ");
	}

	@Test
	void theLogHasNoNamesOrEmails() {
		Tenant broken = newTenant();
		makeChargeWithoutLedger(broken, 5_000);

		awaitLine("Reconciliation mismatch: tenant=" + broken.getId());

		assertThat(lines.messages).noneMatch(m -> m.contains("@") || m.contains("Test Tenant"));
	}

	@Test
	void settingsThatMakeNoSenseAreRefused() {
		ReconciliationProperties bad = new ReconciliationProperties();
		bad.setDelay(Duration.ZERO);
		assertThatThrownBy(bad::check).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("delay");

		ReconciliationProperties negative = new ReconciliationProperties();
		negative.setInitialDelay(Duration.ofSeconds(-1));
		assertThatThrownBy(negative::check).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("initial-delay");

		ReconciliationProperties defaults = new ReconciliationProperties();
		defaults.check();
		assertThat(defaults.getInitialDelay()).isEqualTo(Duration.ofMinutes(1));
		assertThat(defaults.getDelay()).isEqualTo(Duration.ofHours(1));
	}

	/** Waits until some line of the job log starts with the text. */
	private void awaitLine(String start) {
		Awaitility.await().atMost(Duration.ofSeconds(30))
				.untilAsserted(() -> assertThat(lines.messages).anyMatch(m -> m.startsWith(start)));
	}

	private long count(String start) {
		return lines.messages.stream().filter(m -> m.startsWith(start)).count();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	/**
	 * A charge with an order, but with a ledger transaction id that does not exist: the cash balance is 0 and
	 * the charges add up to the amount, so the reconciliation has something to report.
	 */
	private void makeChargeWithoutLedger(Tenant tenant, int amountCents) {
		User buyer = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		event = events.save(event);
		Seat seat = new Seat(tenant.getId(), event.getId(), "S1", amountCents);
		seat.hold();
		seats.save(seat);
		SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
				Instant.now().plus(5, ChronoUnit.MINUTES)));
		Order order = orders.save(new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), amountCents));
		charges.save(new Charge(tenant.getId(), buyer.getId(), order.getId(), amountCents, UUID.randomUUID(),
				"key-" + UUID.randomUUID()));
	}
}
