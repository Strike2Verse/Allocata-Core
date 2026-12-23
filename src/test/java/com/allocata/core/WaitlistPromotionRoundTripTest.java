package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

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
import com.allocata.core.hold.SeatHold;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxStatus;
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
 * The whole trip of a promotion on throwaway Postgres, Redis and RabbitMQ containers: the only
 * seat of an event is held, two buyers join the waitlist, the hold is released, the relay sends
 * the event, the consumer receives it, and the first buyer in line is PROMOTED. Nobody calls the
 * relay or the consumer by hand. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		// The hold sweep stays out of the way. The relay runs often and sends to RabbitMQ, and the
		// consumer is on, which the test settings turn off for the other tests.
		"allocata.holds.sweep-delay=1h", "allocata.outbox.relay-delay=200ms", "allocata.outbox.publisher=rabbit",
		"allocata.queue.consumer-enabled=true" })
@Testcontainers
class WaitlistPromotionRoundTripTest {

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
	void aReleasedHoldPromotesTheFirstBuyerInLineThroughRabbitMq() {
		Tenant tenant = tenants.save(new Tenant("Fake Arena", "promo-trip-" + UUID.randomUUID()));
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser first = newBuyer(tenant);
		CurrentUser second = newBuyer(tenant);

		// The only seat is held, so the event is sold out and two buyers join the line, first then second.
		SeatHold hold = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(first, event.getId());
		waitlist.join(second, event.getId());
		assertThat(statusOf(first, event)).isEqualTo(WaitlistStatus.WAITING);

		// The holder lets go. The hold ending writes its event; the relay and the consumer do the rest.
		releaseService.release(holder, hold.getId());

		Awaitility.await().atMost(Duration.ofSeconds(30))
				.untilAsserted(() -> assertThat(statusOf(first, event)).isEqualTo(WaitlistStatus.PROMOTED));
		assertThat(statusOf(second, event)).isEqualTo(WaitlistStatus.WAITING);

		// The promotion wrote its own event, with ids only, and the relay sends it too.
		List<OutboxEvent> promotions = outbox.findAll().stream()
				.filter(e -> e.getTenantId().equals(tenant.getId()))
				.filter(e -> e.getEventType().equals(OutboxEventTypes.WAITLIST_PROMOTED)).toList();
		assertThat(promotions).hasSize(1);
		WaitlistEntry entry = entries.findByEventIdAndUserId(event.getId(), first.userId()).orElseThrow();
		assertThat(promotions.get(0).getAggregateId()).isEqualTo(entry.getId());
		Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(
				outbox.findById(promotions.get(0).getId()).orElseThrow().getStatus()).isEqualTo(OutboxStatus.SENT));
	}

	private CurrentUser newBuyer(Tenant tenant) {
		User buyer = users.save(new User(tenant.getId(), "buyer-" + UUID.randomUUID() + "@example.com", UserRole.BUYER));
		return new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
	}

	private WaitlistStatus statusOf(CurrentUser buyer, Event event) {
		return entries.findByEventIdAndUserId(event.getId(), buyer.userId()).orElseThrow().getStatus();
	}
}
