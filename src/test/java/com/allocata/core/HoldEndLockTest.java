package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.HoldExpiryService;
import com.allocata.core.hold.HoldReleaseService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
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
 * A hold that is being paid cannot be ended under the payment's feet, on throwaway Postgres and
 * Redis containers. The test plays the payment by hand: it locks the hold, turns hold, order and seat
 * into a purchase, and keeps the transaction open. Meanwhile the expiry or the release of the same
 * hold starts, and it must wait for the payment and then see the purchase, instead of reading the old
 * status and writing over it. All data is fake.
 */
// The sweep is pushed far away, so only the test ends holds.
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.holds.sweep-delay=1h" })
@Testcontainers
class HoldEndLockTest {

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
	private HoldExpiryService expiry;

	@Autowired
	private HoldReleaseService release;

	@Autowired
	private PlatformTransactionManager transactionManager;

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
	void theExpiryWaitsForAPaymentAndThenDoesNothing() throws Exception {
		Fixture f = newFixture(Instant.now().minus(1, ChronoUnit.MINUTES));

		Object result = endWhilePaying(f, () -> expiry.expire(f.hold.getId()));

		assertThat(result).isEqualTo(java.util.Optional.empty());
		assertPaid(f);
	}

	@Test
	void theReleaseWaitsForAPaymentAndThenIsRefused() throws Exception {
		Fixture f = newFixture(Instant.now().plus(5, ChronoUnit.MINUTES));

		assertThatThrownBy(() -> endWhilePaying(f, () -> release.release(f.buyer, f.hold.getId())))
				.hasCauseInstanceOf(ApiException.class)
				.cause().satisfies(e -> assertThat(((ApiException) e).code())
						.isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));

		assertPaid(f);
	}

	private void assertPaid(Fixture f) {
		assertThat(holds.findById(f.hold.getId()).orElseThrow().getStatus()).isEqualTo(HoldStatus.CONVERTED);
		assertThat(orders.findById(f.order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
		assertThat(seats.findById(f.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.SOLD);
	}

	/**
	 * Starts a "payment" that locks the hold and keeps its transaction open, then starts the call that
	 * ends the hold, gives it time to run into the lock, and lets the payment commit. Returns what the
	 * call returned, or throws what it threw.
	 */
	private <T> T endWhilePaying(Fixture f, Callable<T> ending) throws Exception {
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch commit = new CountDownLatch(1);
		TransactionTemplate transaction = new TransactionTemplate(transactionManager);
		try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
			Future<?> payment = pool.submit(() -> transaction.executeWithoutResult(status -> {
				SeatHold hold = holds.findByIdForUpdate(f.hold.getId()).orElseThrow();
				hold.convert();
				orders.findById(f.order.getId()).orElseThrow().pay();
				seats.findById(f.seat.getId()).orElseThrow().sell();
				locked.countDown();
				try {
					commit.await(30, TimeUnit.SECONDS);
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}));
			assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();
			Future<T> ended = pool.submit(ending);
			// Long enough for the call to read the hold, if it does not wait for the lock.
			Thread.sleep(500);
			commit.countDown();
			payment.get(30, TimeUnit.SECONDS);
			return ended.get(30, TimeUnit.SECONDS);
		}
	}

	/** A buyer with a pending order for a held seat. */
	private Fixture newFixture(Instant holdExpiresAt) {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User user = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = new Seat(tenant.getId(), event.getId(), "A1", 5000);
		seat.hold();
		seats.save(seat);
		SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), user.getId(), holdExpiresAt));
		Order order = orders.save(new Order(tenant.getId(), user.getId(), seat.getId(), hold.getId(), 5000));
		return new Fixture(new CurrentUser(user.getId(), tenant.getId(), UserRole.BUYER), seat, hold, order);
	}

	private record Fixture(CurrentUser buyer, Seat seat, SeatHold hold, Order order) {
	}
}
