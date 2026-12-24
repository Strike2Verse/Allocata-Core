package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldExpirySweeper;
import com.allocata.core.hold.HoldReleaseService;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.queue.OutboxEventHandler;
import com.allocata.core.queue.ReceivedEvent;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.allocata.core.waitlist.WaitlistEntryRepository;
import com.allocata.core.waitlist.WaitlistService;
import com.allocata.core.waitlist.WaitlistStatus;

/**
 * The seat passing from buyer to buyer, on throwaway Postgres and Redis containers. The claim
 * window is one second here. A buyer who lets it pass becomes EXPIRED and the next buyer in line is
 * promoted, until nobody is left and the seat is for sale again.
 *
 * <p>The hold really expires, through the sweep. The events it writes are handed to the app's own
 * handler by hand, as the consumer would, so RabbitMQ is not needed; the whole trip through it is
 * tested later. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.waitlist.claim-window=1s",
		// The sweep is called by hand in this test, so the schedule stays out of the way.
		"allocata.holds.sweep-delay=1h" })
@Testcontainers
class WaitlistCascadeTest {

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
	private WaitlistService waitlist;

	@Autowired
	private HoldService holdService;

	@Autowired
	private HoldReleaseService releaseService;

	@Autowired
	private HoldExpirySweeper sweeper;

	@Autowired
	private OutboxEventHandler handler;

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
	private SeatHoldRepository holds;

	@Autowired
	private WaitlistEntryRepository entries;

	@Autowired
	private OutboxEventRepository outbox;

	/** The endings already handed to the handler, so each is delivered once. */
	private final Set<UUID> delivered = new HashSet<>();

	@Test
	void theSeatPassesFromBuyerToBuyerUntilNobodyIsLeft() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser one = newBuyer(tenant);
		CurrentUser two = newBuyer(tenant);
		CurrentUser three = newBuyer(tenant);
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(one, event.getId());
		waitlist.join(two, event.getId());
		waitlist.join(three, event.getId());

		// The holder lets go: buyer 1 is promoted and holds the seat.
		releaseService.release(holder, first.getId());
		deliverEndings(tenant);
		assertThat(statuses(event, one, two, three)).containsExactly(WaitlistStatus.PROMOTED, WaitlistStatus.WAITING,
				WaitlistStatus.WAITING);
		assertThat(activeHoldOf(one, event)).isNotNull();

		// Buyer 1 lets the window pass: expired, and buyer 2 is promoted.
		expireHoldOf(one, event);
		deliverEndings(tenant);
		assertThat(statuses(event, one, two, three)).containsExactly(WaitlistStatus.EXPIRED, WaitlistStatus.PROMOTED,
				WaitlistStatus.WAITING);
		assertThat(activeHoldOf(two, event)).isNotNull();
		// Buyer 3 moved up to the first place, because the two ahead have left the line.
		assertThat(waitlist.place(three, event.getId()).position()).isEqualTo(1);

		// Buyer 2 lets it pass too: buyer 3 is promoted.
		expireHoldOf(two, event);
		deliverEndings(tenant);
		assertThat(statuses(event, one, two, three)).containsExactly(WaitlistStatus.EXPIRED, WaitlistStatus.EXPIRED,
				WaitlistStatus.PROMOTED);
		assertThat(activeHoldOf(three, event)).isNotNull();

		// Buyer 3 lets it pass: nobody is left, so the seat is for sale again.
		expireHoldOf(three, event);
		deliverEndings(tenant);
		assertThat(statuses(event, one, two, three)).containsExactly(WaitlistStatus.EXPIRED, WaitlistStatus.EXPIRED,
				WaitlistStatus.EXPIRED);
		CurrentUser fresh = newBuyer(tenant);
		assertThat(holdService.hold(fresh, event.getId(), seat.getId()).getStatus()).isEqualTo(HoldStatus.ACTIVE);
	}

	@Test
	void aPromotedBuyerWhoGivesTheSeatBackAlsoPassesItOn() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser one = newBuyer(tenant);
		CurrentUser two = newBuyer(tenant);
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(one, event.getId());
		waitlist.join(two, event.getId());
		releaseService.release(holder, first.getId());
		deliverEndings(tenant);

		// Buyer 1 does not want the seat and releases the hold, before the window ends.
		releaseService.release(one, activeHoldOf(one, event).getId());
		deliverEndings(tenant);

		assertThat(statuses(event, one, two)).containsExactly(WaitlistStatus.EXPIRED, WaitlistStatus.PROMOTED);
		assertThat(activeHoldOf(two, event)).isNotNull();
	}

	@Test
	void aHoldThatEndsForABuyerWhoWasNotPromotedChangesNoEntry() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser waiting = newBuyer(tenant);
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(waiting, event.getId());

		// The holder had no waitlist entry. Their hold ending promotes the waiting buyer and changes no one else.
		releaseService.release(holder, first.getId());
		deliverEndings(tenant);

		assertThat(statuses(event, waiting)).containsExactly(WaitlistStatus.PROMOTED);
		assertThat(entries.findAll().stream().filter(e -> e.getEventId().equals(event.getId()))).hasSize(1);
	}

	// Helpers

	/** Hands every hold ending that was not handled yet to the handler, oldest first, as the consumer would. */
	private void deliverEndings(Tenant tenant) {
		outbox.findAll().stream()
				.filter(e -> e.getTenantId().equals(tenant.getId()))
				.filter(e -> e.getEventType().equals(OutboxEventTypes.HOLD_EXPIRED)
						|| e.getEventType().equals(OutboxEventTypes.HOLD_RELEASED))
				.sorted(Comparator.comparing(OutboxEvent::getCreatedAt))
				.filter(e -> delivered.add(e.getId()))
				.forEach(e -> handler.handle(new ReceivedEvent(e.getEventType(), e.getId().toString(),
						e.getTenantId().toString(), e.getPayload())));
	}

	/** Lets the hold's time run out and sweeps, as the schedule would. */
	private void expireHoldOf(CurrentUser buyer, Event event) {
		UUID holdId = activeHoldOf(buyer, event).getId();
		Awaitility.await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(300)).until(() -> {
			sweeper.sweep();
			return holds.findById(holdId).orElseThrow().getStatus() == HoldStatus.EXPIRED;
		});
	}

	private SeatHold activeHoldOf(CurrentUser buyer, Event event) {
		return holds.findActiveByBuyerAndEvent(event.getTenantId(), event.getId(), buyer.userId()).stream()
				.findFirst().orElse(null);
	}

	private WaitlistStatus[] statuses(Event event, CurrentUser... buyers) {
		WaitlistStatus[] result = new WaitlistStatus[buyers.length];
		for (int i = 0; i < buyers.length; i++) {
			result[i] = entries.findByEventIdAndUserId(event.getId(), buyers[i].userId()).orElseThrow().getStatus();
		}
		return result;
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "cascade-" + UUID.randomUUID().toString().substring(0, 8)));
	}

	private Event newEvent(Tenant tenant) {
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return events.save(event);
	}

	private CurrentUser newBuyer(Tenant tenant) {
		User buyer = users.save(new User(tenant.getId(), "buyer-" + UUID.randomUUID() + "@example.com", UserRole.BUYER));
		return new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
	}
}
