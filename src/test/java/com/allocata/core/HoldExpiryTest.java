package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.EndedHold;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldExpiryService;
import com.allocata.core.hold.HoldExpirySweeper;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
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
 * Ending holds whose time has passed, on throwaway Postgres and Redis containers. The tests
 * create holds that are already overdue, so they never wait. All data is fake.
 */
// The sweep is pushed far away, so it cannot expire a hold before the test does.
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.holds.sweep-delay=1h" })
@Testcontainers
class HoldExpiryTest {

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
	private HoldExpirySweeper sweeper;

	@Autowired
	private HoldService holdService;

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
	private OrderRepository orders;

	@Autowired
	private OutboxEventRepository outbox;

	@Test
	void anOverdueHoldExpiresOnceAndFreesItsSeat() {
		SeatHold hold = newHold(Instant.now().minus(1, ChronoUnit.MINUTES), HoldStatus.ACTIVE);
		Seat seat = seats.findById(hold.getSeatId()).orElseThrow();

		assertThat(expiry.expire(hold.getId()))
				.contains(new EndedHold(hold.getTenantId(), seat.getEventId(), seat.getId(), hold.getUserId()));

		assertThat(statusOf(hold)).isEqualTo(HoldStatus.EXPIRED);
		assertThat(seatStatusOf(hold)).isEqualTo(SeatStatus.AVAILABLE);
		assertThat(expiry.expire(hold.getId())).isEmpty();
	}

	@Test
	void anExpiredHoldCancelsItsPendingOrder() {
		SeatHold hold = newHold(Instant.now().minus(1, ChronoUnit.MINUTES), HoldStatus.ACTIVE);
		Order order = orders.save(new Order(hold.getTenantId(), hold.getUserId(), hold.getSeatId(), hold.getId(), 5000));

		assertThat(expiry.expire(hold.getId())).isPresent();

		assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
		assertThat(statusOf(hold)).isEqualTo(HoldStatus.EXPIRED);
		assertThat(seatStatusOf(hold)).isEqualTo(SeatStatus.AVAILABLE);
	}

	@Test
	void anExpiredHoldWritesOneHoldExpiredEventAndNoSecondOne() {
		SeatHold hold = newHold(Instant.now().minus(1, ChronoUnit.MINUTES), HoldStatus.ACTIVE);

		expiry.expire(hold.getId());
		expiry.expire(hold.getId());

		assertThat(outboxOf(hold)).singleElement().satisfies(written -> {
			assertThat(written.getEventType()).isEqualTo("HOLD_EXPIRED");
			assertThat(written.getAggregateId()).isEqualTo(hold.getId());
			assertThat(written.getPayload()).contains(hold.getId().toString(), hold.getSeatId().toString());
		});
	}

	@Test
	void anExpiredHoldWithAPendingOrderWritesBothEvents() {
		SeatHold hold = newHold(Instant.now().minus(1, ChronoUnit.MINUTES), HoldStatus.ACTIVE);
		Order order = orders.save(new Order(hold.getTenantId(), hold.getUserId(), hold.getSeatId(), hold.getId(), 5000));

		expiry.expire(hold.getId());

		assertThat(outboxOf(hold)).extracting(OutboxEvent::getEventType)
				.containsExactly("HOLD_EXPIRED", "ORDER_CANCELLED");
		assertThat(outboxOf(hold).get(1).getAggregateId()).isEqualTo(order.getId());
		assertThat(outboxOf(hold).get(1).getPayload()).contains(order.getId().toString(), "HOLD_EXPIRED");
	}

	@Test
	void aHoldThatIsNotDueWritesNoEvent() {
		SeatHold hold = newHold(Instant.now().plus(5, ChronoUnit.MINUTES), HoldStatus.ACTIVE);

		expiry.expire(hold.getId());

		assertThat(outboxOf(hold)).isEmpty();
	}

	@Test
	void aHoldThatIsNotDueKeepsItsOrder() {
		SeatHold hold = newHold(Instant.now().plus(10, ChronoUnit.MINUTES), HoldStatus.ACTIVE);
		Order order = orders.save(new Order(hold.getTenantId(), hold.getUserId(), hold.getSeatId(), hold.getId(), 5000));

		assertThat(expiry.expire(hold.getId())).isEmpty();

		assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
	}

	@Test
	void aHoldThatIsNotDueIsLeftAlone() {
		SeatHold hold = newHold(Instant.now().plus(10, ChronoUnit.MINUTES), HoldStatus.ACTIVE);

		assertThat(expiry.expire(hold.getId())).isEmpty();

		assertThat(statusOf(hold)).isEqualTo(HoldStatus.ACTIVE);
		assertThat(seatStatusOf(hold)).isEqualTo(SeatStatus.HELD);
	}

	@Test
	void anEndedHoldAndAnUnknownHoldAreLeftAlone() {
		SeatHold converted = newHold(Instant.now().minus(1, ChronoUnit.MINUTES), HoldStatus.CONVERTED);

		assertThat(expiry.expire(converted.getId())).isEmpty();
		assertThat(expiry.expire(UUID.randomUUID())).isEmpty();

		assertThat(statusOf(converted)).isEqualTo(HoldStatus.CONVERTED);
		assertThat(seatStatusOf(converted)).isEqualTo(SeatStatus.HELD);
	}

	@Test
	void anotherBuyerCanTakeTheSeatOfAnExpiredHold() {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		CurrentUser first = newBuyer(tenant, "first@example.com");
		CurrentUser second = newBuyer(tenant, "second@example.com");
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		Seat otherSeat = seats.save(new Seat(tenant.getId(), event.getId(), "A2", 5000));
		loader.load();

		SeatHold hold = holdService.hold(first, event.getId(), seat.getId());
		assertThatThrownBy(() -> holdService.hold(second, event.getId(), seat.getId()))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.SEATS_SOLD_OUT));

		makeOverdue(hold);
		sweeper.sweep();

		SeatHold taken = holdService.hold(second, event.getId(), seat.getId());
		assertThat(statusOf(hold)).isEqualTo(HoldStatus.EXPIRED);
		assertThat(statusOf(taken)).isEqualTo(HoldStatus.ACTIVE);
		assertThat(seatStatusOf(taken)).isEqualTo(SeatStatus.HELD);
		// The first buyer is no longer counted as holding, so they can hold a seat again.
		assertThat(statusOf(holdService.hold(first, event.getId(), otherSeat.getId()))).isEqualTo(HoldStatus.ACTIVE);
	}

	// Helpers

	private CurrentUser newBuyer(Tenant tenant, String email) {
		User buyer = users.save(new User(tenant.getId(), email, UserRole.BUYER));
		return new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
	}

	/** Moves the expiry time into the past, so the test does not wait 10 minutes. */
	private void makeOverdue(SeatHold hold) {
		SeatHold saved = holds.findById(hold.getId()).orElseThrow();
		ReflectionTestUtils.setField(saved, "expiresAt", Instant.now().minus(1, ChronoUnit.MINUTES));
		holds.save(saved);
	}

	/** A held seat of a new tenant with one hold on it. */
	private SeatHold newHold(Instant expiresAt, HoldStatus status) {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User buyer = users.save(new User(tenant.getId(), "buyer@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = new Seat(tenant.getId(), event.getId(), "A1", 5000);
		seat.hold();
		seats.save(seat);
		SeatHold hold = new SeatHold(tenant.getId(), seat.getId(), buyer.getId(), expiresAt);
		ReflectionTestUtils.setField(hold, "status", status);
		return holds.save(hold);
	}

	/** The events of the hold's tenant, oldest first. */
	private List<OutboxEvent> outboxOf(SeatHold hold) {
		return outbox.findAll().stream().filter(written -> written.getTenantId().equals(hold.getTenantId()))
				.sorted(Comparator.comparing(OutboxEvent::getCreatedAt)).toList();
	}

	private HoldStatus statusOf(SeatHold hold) {
		return holds.findById(hold.getId()).orElseThrow().getStatus();
	}

	private SeatStatus seatStatusOf(SeatHold hold) {
		return seats.findById(hold.getSeatId()).orElseThrow().getStatus();
	}
}
