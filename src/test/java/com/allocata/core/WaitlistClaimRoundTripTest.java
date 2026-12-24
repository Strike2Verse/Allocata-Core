package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldReleaseService;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.allocata.core.waitlist.WaitlistEntry;
import com.allocata.core.waitlist.WaitlistEntryRepository;
import com.allocata.core.waitlist.WaitlistService;
import com.allocata.core.waitlist.WaitlistStatus;

/**
 * The whole claim window on throwaway Postgres, Redis and RabbitMQ containers, with nothing called
 * by hand after the release. The window is two seconds. The only seat is held and two buyers wait.
 * The holder lets go, buyer 1 is promoted and lets the window pass, buyer 2 is promoted and lets it
 * pass too, and then the seat is for sale again. The hold expiry, the relay, RabbitMQ and the
 * consumer all run on their own schedules. All data is fake.
 *
 * <p>The test does not look at who holds the seat at a given moment, because that depends on the
 * clock. It checks the promotions the app wrote, in order, and where each buyer ends up.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.waitlist.claim-window=2s",
		// The sweep and the relay run often, the relay sends to RabbitMQ, and the consumer is on,
		// which the test settings turn off for the other tests.
		"allocata.holds.sweep-delay=500ms", "allocata.outbox.relay-delay=200ms", "allocata.outbox.publisher=rabbit",
		"allocata.queue.consumer-enabled=true" })
@Testcontainers
class WaitlistClaimRoundTripTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	@Container
	static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4-alpine")
			.withExposedPorts(5672)
			.waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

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
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
		registry.add("spring.rabbitmq.username", () -> "guest");
		registry.add("spring.rabbitmq.password", () -> "guest");
	}

	@Autowired
	private HoldService holdService;

	@Autowired
	private HoldReleaseService releaseService;

	@Autowired
	private WaitlistService waitlist;

	@Autowired
	private FreeSeatLoader loader;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Autowired
	private WaitlistEntryRepository entries;

	@Autowired
	private OutboxEventRepository outbox;

	@Test
	void aSeatPassesThroughTwoBuyersWhoLetTheWindowPassAndIsThenForSaleAgain() {
		Tenant tenant = tenants.save(new Tenant("Fake Arena", "claim-trip-" + UUID.randomUUID()));
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser one = newBuyer(tenant);
		CurrentUser two = newBuyer(tenant);
		CurrentUser fresh = newBuyer(tenant);

		// The only seat is held, so two buyers join the line, first one then two.
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(one, event.getId());
		waitlist.join(two, event.getId());

		// The holder lets go. From here the app does everything on its own.
		releaseService.release(holder, first.getId());

		// Both buyers are promoted in turn, and both let the window pass, so both end EXPIRED.
		Awaitility.await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(300)).untilAsserted(() -> {
			assertThat(statusOf(one, event)).isEqualTo(WaitlistStatus.EXPIRED);
			assertThat(statusOf(two, event)).isEqualTo(WaitlistStatus.EXPIRED);
		});

		// The app wrote two promotions, buyer 1 first and then buyer 2, each with the seat and a hold.
		List<OutboxEvent> promotions = outbox.findAll().stream()
				.filter(e -> e.getTenantId().equals(tenant.getId()))
				.filter(e -> e.getEventType().equals(OutboxEventTypes.WAITLIST_PROMOTED))
				.sorted(Comparator.comparing(OutboxEvent::getCreatedAt)).toList();
		assertThat(promotions).hasSize(2);
		assertThat(promotions.get(0).getAggregateId()).isEqualTo(entryOf(one, event).getId());
		assertThat(promotions.get(1).getAggregateId()).isEqualTo(entryOf(two, event).getId());
		assertThat(promotions).allSatisfy(promotion -> assertThat(promotion.getPayload())
				.contains(seat.getId().toString(), "hold_id", "expires_at"));

		// Nobody is left in line, so the seat is for sale to anyone again. The seat goes back on sale a
		// moment after the last hold expires, so the buyer may need a second try.
		AtomicReference<SeatHold> taken = new AtomicReference<>();
		Awaitility.await().atMost(Duration.ofSeconds(20)).ignoreExceptions().until(() -> {
			taken.set(holdService.hold(fresh, event.getId(), seat.getId()));
			return true;
		});
		assertThat(taken.get().getStatus()).isEqualTo(HoldStatus.ACTIVE);
	}

	private CurrentUser newBuyer(Tenant tenant) {
		User buyer = users.save(new User(tenant.getId(), "buyer-" + UUID.randomUUID() + "@example.com", UserRole.BUYER));
		return new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
	}

	private WaitlistEntry entryOf(CurrentUser buyer, Event event) {
		return entries.findByEventIdAndUserId(event.getId(), buyer.userId()).orElseThrow();
	}

	private WaitlistStatus statusOf(CurrentUser buyer, Event event) {
		return entryOf(buyer, event).getStatus();
	}
}
