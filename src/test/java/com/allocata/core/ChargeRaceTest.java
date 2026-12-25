package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.charge.ChargeRepository;
import com.allocata.core.charge.ChargeService;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.HoldExpiryService;
import com.allocata.core.hold.HoldReleaseService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Payments under load, on throwaway Postgres and Redis containers: many buyers paying at once,
 * one request sent many times, and a payment racing the end of its own hold. After each test the
 * database must hold exactly the right money and every seat in one clear state. Each test has a
 * tenant of its own, because the ledger cannot delete rows. All data is fake.
 */
// The sweep is pushed far away, so only the test ends holds.
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.holds.sweep-delay=1h" })
@Testcontainers
class ChargeRaceTest {

	private static final int PRICE = 2500;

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
	private ChargeService service;

	@Autowired
	private HoldExpiryService expiry;

	@Autowired
	private HoldReleaseService release;

	@Autowired
	private LedgerService ledger;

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
	private OutboxEventRepository outbox;

	@Test
	void aHundredBuyersPayAtOnceAndTheMoneyAddsUp() throws Exception {
		Fixture f = newFixture();
		List<Callable<ChargeService.Result>> tasks = new ArrayList<>();
		List<Order> placed = new ArrayList<>();
		for (int i = 0; i < 100; i++) {
			Buyer buyer = f.newBuyer("S" + i, Instant.now().plus(10, ChronoUnit.MINUTES));
			placed.add(buyer.order());
			tasks.add(() -> service.charge(buyer.user(), buyer.order().getId(), "key-" + buyer.order().getId()));
		}

		List<Outcome<ChargeService.Result>> outcomes = runTogether(tasks);

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error).isNull());
		assertThat(outcomes).allSatisfy(o -> assertThat(o.value.repeated()).isFalse());
		assertThat(charges.findAll().stream().filter(c -> c.getTenantId().equals(f.tenant.getId()))).hasSize(100);
		assertThat(ledger.balance(f.tenant.getId(), LedgerAccount.CASH)).isEqualTo(100L * PRICE);
		assertThat(ledger.balance(f.tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(-100L * PRICE);
		assertThat(ledger.total(f.tenant.getId())).isZero();
		assertThat(placed).allSatisfy(o -> {
			assertThat(orders.findById(o.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
			assertThat(seats.findById(o.getSeatId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.SOLD);
		});
		assertThat(paidEvents(f.tenant)).isEqualTo(100);
	}

	@Test
	void tenRequestsWithOneKeyMakeOneCharge() throws Exception {
		Fixture f = newFixture();
		Buyer buyer = f.newBuyer("S1", Instant.now().plus(10, ChronoUnit.MINUTES));
		List<Callable<ChargeService.Result>> tasks = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			tasks.add(() -> service.charge(buyer.user(), buyer.order().getId(), "same-key"));
		}

		List<Outcome<ChargeService.Result>> outcomes = runTogether(tasks);

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error).isNull());
		assertThat(outcomes.stream().map(o -> o.value.charge().getId()).distinct()).hasSize(1);
		assertThat(outcomes.stream().filter(o -> !o.value.repeated())).hasSize(1);
		assertThat(charges.findAll().stream().filter(c -> c.getTenantId().equals(f.tenant.getId()))).hasSize(1);
		assertThat(ledger.balance(f.tenant.getId(), LedgerAccount.CASH)).isEqualTo(PRICE);
		assertThat(ledger.total(f.tenant.getId())).isZero();
		assertThat(paidEvents(f.tenant)).isEqualTo(1);
	}

	/**
	 * A payment against the end of its own hold: the sweep (even rounds, after the hold's time) or the
	 * buyer's release (odd rounds, at once). Either side may win, but only one, and the order, hold,
	 * seat and ledger must agree about who it was.
	 */
	@Test
	void aPaymentAndTheEndOfItsHoldHaveOneWinner() throws Exception {
		Fixture f = newFixture();
		List<String> broken = new ArrayList<>();
		int paid = 0;
		for (int round = 0; round < 30; round++) {
			long lifeMillis = 20 + (round * 7L) % 60;
			Instant expiresAt = Instant.now().plus(lifeMillis, ChronoUnit.MILLIS);
			Buyer buyer = f.newBuyer("R" + round, expiresAt);
			boolean sweep = round % 2 == 0;
			int r = round;
			List<Callable<Object>> tasks = List.of(
					() -> service.charge(buyer.user(), buyer.order().getId(), "key-" + r),
					() -> {
						if (sweep) {
							Thread.sleep(Math.max(0, expiresAt.toEpochMilli() - Instant.now().toEpochMilli()) + 2);
							return expiry.expire(buyer.hold().getId());
						}
						return release.release(buyer.user(), buyer.hold().getId());
					});

			List<Outcome<Object>> outcomes = runTogether(tasks);

			// A loser may be refused, but it may not fail in any other way.
			if (outcomes.get(0).error != null && !(outcomes.get(0).error instanceof ApiException)) {
				broken.add("round " + round + " payment failed with " + outcomes.get(0).error);
			}
			Throwable ender = outcomes.get(1).error;
			if (ender != null && !(ender instanceof ApiException) && !(ender instanceof OptimisticLockingFailureException)) {
				broken.add("round " + round + " end failed with " + ender);
			}
			Order order = orders.findById(buyer.order().getId()).orElseThrow();
			HoldStatus holdStatus = holds.findById(buyer.hold().getId()).orElseThrow().getStatus();
			SeatStatus seatStatus = seats.findById(buyer.hold().getSeatId()).orElseThrow().getStatus();
			boolean charged = charges.findByOrderId(order.getId()).isPresent();
			if (order.getStatus() == OrderStatus.PAID) {
				paid++;
				if (holdStatus != HoldStatus.CONVERTED || seatStatus != SeatStatus.SOLD || !charged) {
					broken.add("round " + round + " paid but hold " + holdStatus + ", seat " + seatStatus
							+ ", charge " + charged);
				}
			}
			else if (order.getStatus() != OrderStatus.CANCELLED
					|| (holdStatus != HoldStatus.EXPIRED && holdStatus != HoldStatus.RELEASED)
					|| seatStatus != SeatStatus.AVAILABLE || charged) {
				broken.add("round " + round + " not paid but order " + order.getStatus() + ", hold " + holdStatus
						+ ", seat " + seatStatus + ", charge " + charged);
			}
		}

		assertThat(broken).isEmpty();
		assertThat(ledger.balance(f.tenant.getId(), LedgerAccount.CASH)).isEqualTo((long) paid * PRICE);
		assertThat(ledger.total(f.tenant.getId())).isZero();
		assertThat(paidEvents(f.tenant)).isEqualTo(paid);
	}

	private long paidEvents(Tenant tenant) {
		return outbox.findAll().stream().filter(e -> e.getTenantId().equals(tenant.getId()))
				.filter(e -> e.getEventType().equals(OutboxEventTypes.ORDER_PAID)).count();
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

	/** A buyer with a pending order for a held seat. */
	private record Buyer(CurrentUser user, SeatHold hold, Order order) {
	}

	/** One tenant with one event on sale. */
	private Fixture newFixture() {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return new Fixture(tenant, events.save(event));
	}

	private final class Fixture {
		final Tenant tenant;
		final Event event;

		Fixture(Tenant tenant, Event event) {
			this.tenant = tenant;
			this.event = event;
		}

		Buyer newBuyer(String seatLabel, Instant holdExpiresAt) {
			User user = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
			Seat seat = new Seat(tenant.getId(), event.getId(), seatLabel, PRICE);
			seat.hold();
			seats.save(seat);
			SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), user.getId(), holdExpiresAt));
			Order order = orders.save(new Order(tenant.getId(), user.getId(), seat.getId(), hold.getId(), PRICE));
			return new Buyer(new CurrentUser(user.getId(), tenant.getId(), UserRole.BUYER), hold, order);
		}
	}
}
