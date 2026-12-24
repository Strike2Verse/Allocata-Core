package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldReleaseService;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.outbox.OutboxEvent;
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
import com.allocata.core.waitlist.WaitlistEntry;
import com.allocata.core.waitlist.WaitlistEntryRepository;
import com.allocata.core.waitlist.WaitlistPromotionService;
import com.allocata.core.waitlist.WaitlistService;
import com.allocata.core.waitlist.WaitlistStatus;

/**
 * The claim window on throwaway Postgres and Redis containers: the buyer who is promoted holds the
 * freed seat for the length of the window, nobody else can take it meanwhile, and when the seat has
 * already been taken nobody is promoted. The promotion is called directly here; the trip through
 * RabbitMQ is tested later. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.waitlist.claim-window=2h" })
@Testcontainers
class WaitlistClaimWindowTest {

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
	private WaitlistPromotionService promotion;

	@Autowired
	private WaitlistService waitlist;

	@Autowired
	private HoldService holdService;

	@Autowired
	private HoldReleaseService releaseService;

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

	@Test
	void thePromotedBuyerHoldsTheFreedSeatForTheClaimWindow() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser waiting = newBuyer(tenant);
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(waiting, event.getId());
		releaseService.release(holder, first.getId());

		Optional<WaitlistEntry> promoted = promotion.promoteNext(tenant.getId(), event.getId(), seat.getId());

		assertThat(promoted).isPresent();
		assertThat(statusOf(waiting, event)).isEqualTo(WaitlistStatus.PROMOTED);
		// The seat is held again, for the promoted buyer, until the end of the window (2 hours here).
		assertThat(seats.findById(seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.HELD);
		SeatHold hold = activeHoldOf(waiting, seat);
		assertThat(hold.getExpiresAt()).isBetween(Instant.now().plus(2, ChronoUnit.HOURS).minus(1, ChronoUnit.MINUTES),
				Instant.now().plus(2, ChronoUnit.HOURS).plus(1, ChronoUnit.MINUTES));
	}

	@Test
	void nobodyElseCanTakeTheSeatDuringTheWindow() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser waiting = newBuyer(tenant);
		CurrentUser quick = newBuyer(tenant);
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(waiting, event.getId());
		releaseService.release(holder, first.getId());
		promotion.promoteNext(tenant.getId(), event.getId(), seat.getId());

		// A fresh buyer is too late: the seat is not offered any more.
		assertThatThrownBy(() -> holdService.hold(quick, event.getId(), seat.getId()))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.SEATS_SOLD_OUT));
	}

	@Test
	void thePromotionWritesItsEventWithTheSeatAndTheHold() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser waiting = newBuyer(tenant);
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(waiting, event.getId());
		releaseService.release(holder, first.getId());

		promotion.promoteNext(tenant.getId(), event.getId(), seat.getId());

		SeatHold hold = activeHoldOf(waiting, seat);
		List<OutboxEvent> promotions = outboxOf(tenant, OutboxEventTypes.WAITLIST_PROMOTED);
		assertThat(promotions).hasSize(1);
		assertThat(promotions.get(0).getPayload()).contains(seat.getId().toString(), hold.getId().toString(),
				event.getId().toString(), waiting.userId().toString());
		// The hold is an ordinary hold, so it also wrote HOLD_CREATED, for the first hold and for this one.
		assertThat(outboxOf(tenant, OutboxEventTypes.HOLD_CREATED)).hasSize(2);
	}

	@Test
	void ifTheSeatWasAlreadyTakenNobodyIsPromoted() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser waiting = newBuyer(tenant);
		holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(waiting, event.getId());

		// The seat is still held by someone else, as if a fresh buyer had been quicker.
		Optional<WaitlistEntry> promoted = promotion.promoteNext(tenant.getId(), event.getId(), seat.getId());

		assertThat(promoted).isEmpty();
		assertThat(statusOf(waiting, event)).isEqualTo(WaitlistStatus.WAITING);
		assertThat(outboxOf(tenant, OutboxEventTypes.WAITLIST_PROMOTED)).isEmpty();
	}

	@Test
	void withNobodyWaitingTheFreedSeatStaysForSale() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		CurrentUser holder = newBuyer(tenant);
		CurrentUser fresh = newBuyer(tenant);
		SeatHold first = holdService.hold(holder, event.getId(), seat.getId());
		releaseService.release(holder, first.getId());

		assertThat(promotion.promoteNext(tenant.getId(), event.getId(), seat.getId())).isEmpty();

		// Nobody was promoted, so the seat is still free for anyone.
		assertThat(holdService.hold(fresh, event.getId(), seat.getId()).getStatus()).isEqualTo(HoldStatus.ACTIVE);
	}

	// Helpers

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "claim-" + UUID.randomUUID().toString().substring(0, 8)));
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

	private WaitlistStatus statusOf(CurrentUser buyer, Event event) {
		return entries.findByEventIdAndUserId(event.getId(), buyer.userId()).orElseThrow().getStatus();
	}

	private SeatHold activeHoldOf(CurrentUser buyer, Seat seat) {
		return holds.findAll().stream()
				.filter(hold -> hold.getSeatId().equals(seat.getId()) && hold.getUserId().equals(buyer.userId()))
				.filter(hold -> hold.getStatus() == HoldStatus.ACTIVE)
				.findFirst().orElseThrow();
	}

	private List<OutboxEvent> outboxOf(Tenant tenant, String type) {
		return outbox.findAll().stream().filter(e -> e.getTenantId().equals(tenant.getId()))
				.filter(e -> e.getEventType().equals(type)).toList();
	}
}
