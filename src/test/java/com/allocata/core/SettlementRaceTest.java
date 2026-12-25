package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.charge.Charge;
import com.allocata.core.charge.ChargeRepository;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.settlement.Settlement;
import com.allocata.core.settlement.SettlementRepository;
import com.allocata.core.settlement.SettlementService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Settling again, and settling at the same moment, on a real PostgreSQL: a second run changes nothing, and
 * when many runs reach the same day together, one of them settles it and the fee is posted once. The charges
 * table is emptied before each test. Each test has its own tenants, because the ledger cannot delete rows. No
 * test runs in a transaction of its own, because the database checks each posting at COMMIT. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ SettlementService.class, LedgerService.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class SettlementRaceTest {

	private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
	private static final int THREADS = 10;

	// Same image as docker-compose.yml, so the test matches the real database.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	/** Points the app and Flyway at the container instead of the local stack. */
	@DynamicPropertySource
	static void databaseProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
	}

	@Autowired
	private SettlementService service;

	@Autowired
	private LedgerService ledger;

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

	@Autowired
	private JdbcTemplate jdbc;

	@BeforeEach
	void noChargesYet() {
		jdbc.update("delete from charges");
	}

	@Test
	void aSecondRunChangesNothing() {
		Shop shop = newShop();
		shop.charge(10_000, at(TODAY.minusDays(3), 9));
		shop.charge(10_000, at(TODAY.minusDays(2), 9));
		assertThat(service.settleDueDays(5)).isEqualTo(new SettlementService.Run(2, 0));

		assertThat(service.settleDueDays(5)).isEqualTo(new SettlementService.Run(0, 0));
		assertThat(service.settleDueDays(5)).isEqualTo(new SettlementService.Run(0, 0));

		assertThat(settlementsOf(shop)).hasSize(2);
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-1000);
		assertThat(ledger.total(shop.tenant.getId())).isZero();
	}

	@Test
	void settlingADayAgainSettlesNothing() {
		Shop shop = newShop();
		shop.charge(10_000, at(TODAY.minusDays(3), 9));
		assertThat(service.settle(shop.tenant.getId(), TODAY.minusDays(3), 5)).isPresent();

		assertThat(service.settle(shop.tenant.getId(), TODAY.minusDays(3), 5)).isEmpty();
		// The rate does not matter: a settled day stays as it was settled.
		assertThat(service.settle(shop.tenant.getId(), TODAY.minusDays(3), 50)).isEmpty();

		assertThat(settlementsOf(shop)).hasSize(1);
		assertThat(settlementsOf(shop).get(0).getFeePercent()).isEqualTo(5);
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-500);
	}

	@Test
	void manyThreadsSettlingTheSameDayMakeOneSettlementAndOnePosting() throws Exception {
		Shop shop = newShop();
		shop.charge(10_000, at(TODAY.minusDays(3), 9));
		shop.charge(20_000, at(TODAY.minusDays(3), 10));
		List<Callable<Boolean>> tasks = new ArrayList<>();
		for (int i = 0; i < THREADS; i++) {
			tasks.add(() -> service.settle(shop.tenant.getId(), TODAY.minusDays(3), 5).isPresent());
		}

		List<Outcome<Boolean>> outcomes = runTogether(tasks);

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error).isNull());
		// Exactly one call settled the day, and the others found it settled.
		assertThat(outcomes.stream().filter(o -> o.value)).hasSize(1);
		assertThat(settlementsOf(shop)).hasSize(1);
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-1500);
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(1500);
		assertThat(ledger.total(shop.tenant.getId())).isZero();
	}

	@Test
	void manyRunsAtOnceSettleEveryDayExactlyOnce() throws Exception {
		List<Shop> shops = List.of(newShop(), newShop(), newShop());
		for (Shop shop : shops) {
			shop.charge(10_000, at(TODAY.minusDays(4), 9));
			shop.charge(20_000, at(TODAY.minusDays(2), 9));
		}
		List<Callable<SettlementService.Run>> tasks = new ArrayList<>();
		for (int i = 0; i < THREADS; i++) {
			tasks.add(() -> service.settleDueDays(5));
		}

		List<Outcome<SettlementService.Run>> outcomes = runTogether(tasks);

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error).isNull());
		// Six days were due, each was settled by one run, and no run counted a day as failed.
		assertThat(outcomes.stream().mapToInt(o -> o.value.settled()).sum()).isEqualTo(6);
		assertThat(outcomes.stream().mapToInt(o -> o.value.failed()).sum()).isZero();
		for (Shop shop : shops) {
			assertThat(settlementsOf(shop)).hasSize(2);
			assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-1500);
			assertThat(ledger.total(shop.tenant.getId())).isZero();
		}
	}

	private List<Settlement> settlementsOf(Shop shop) {
		return settlements.findAll().stream().filter(s -> s.getTenantId().equals(shop.tenant.getId())).toList();
	}

	/** Starts every task at the same moment and collects what each returned or threw. */
	private static <T> List<Outcome<T>> runTogether(List<Callable<T>> tasks) throws Exception {
		CountDownLatch ready = new CountDownLatch(tasks.size());
		CountDownLatch go = new CountDownLatch(1);
		List<Future<Outcome<T>>> futures = new ArrayList<>();
		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			for (Callable<T> task : tasks) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					go.await();
					try {
						return new Outcome<>(task.call(), null);
					}
					catch (Throwable e) {
						return new Outcome<>(null, e);
					}
				}));
			}
			ready.await();
			go.countDown();
			List<Outcome<T>> outcomes = new ArrayList<>();
			for (Future<Outcome<T>> future : futures) {
				outcomes.add(future.get());
			}
			return outcomes;
		}
	}

	private record Outcome<T>(T value, Throwable error) {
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
			// The ledger id is only a label here: these tests are about the sum, not about the payment.
			Charge charge = new Charge(tenant.getId(), buyer.getId(), order.getId(), amountCents, UUID.randomUUID(),
					"key-" + UUID.randomUUID());
			ReflectionTestUtils.setField(charge, "createdAt", madeAt);
			charges.save(charge);
		}
	}
}
