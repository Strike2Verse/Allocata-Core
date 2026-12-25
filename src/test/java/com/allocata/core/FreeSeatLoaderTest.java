package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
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
import com.allocata.core.hold.FreeSeatKeys;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldKeys;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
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
 * Checks that the free seat sets in a real Redis match the database, on throwaway Postgres
 * and Redis containers. All data is fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@Testcontainers
class FreeSeatLoaderTest {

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
	private FreeSeatLoader loader;

	@Autowired
	private HoldService holdService;

	@Autowired
	private StringRedisTemplate redis;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Autowired
	private SeatHoldRepository holds;

	@Autowired
	private UserRepository users;

	@BeforeEach
	void emptyRedis() {
		redis.execute((RedisCallback<Void>) connection -> {
			connection.serverCommands().flushAll();
			return null;
		});
	}

	@Test
	void setHoldsExactlyTheAvailableSeatsOfAnOnSaleEvent() {
		Event event = newEvent(newTenant(), true);
		Seat first = newSeat(event, "A1", SeatStatus.AVAILABLE);
		Seat second = newSeat(event, "A2", SeatStatus.AVAILABLE);
		newSeat(event, "A3", SeatStatus.HELD);
		newSeat(event, "A4", SeatStatus.SOLD);

		load();

		assertThat(freeSeats(event)).containsExactlyInAnyOrder(idOf(first), idOf(second));
	}

	@Test
	void theStartupLoadRunsBeforeTheWebServerStarts() {
		assertThat(loader.isRunning()).isTrue();
		assertThat(loader.getPhase()).isLessThan(WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE);
	}

	@Test
	void draftEventsAreNotLoaded() {
		Event draft = newEvent(newTenant(), false);
		newSeat(draft, "A1", SeatStatus.AVAILABLE);

		load();

		assertThat(redis.hasKey(keyOf(draft))).isFalse();
	}

	@Test
	void eachTenantsSeatsAreUnderItsOwnKey() {
		Event event = newEvent(newTenant(), true);
		Event otherEvent = newEvent(newTenant(), true);
		Seat seat = newSeat(event, "A1", SeatStatus.AVAILABLE);
		Seat otherSeat = newSeat(otherEvent, "A1", SeatStatus.AVAILABLE);

		load();

		assertThat(freeSeats(event)).containsExactly(idOf(seat));
		assertThat(freeSeats(otherEvent)).containsExactly(idOf(otherSeat));
	}

	@Test
	void loadingAgainChangesNothingAndRemovesLeftoverIds() {
		Event event = newEvent(newTenant(), true);
		Seat seat = newSeat(event, "A1", SeatStatus.AVAILABLE);
		load();
		redis.opsForSet().add(keyOf(event), "leftover-id");

		load();
		load();

		assertThat(freeSeats(event)).containsExactly(idOf(seat));
	}

	@Test
	void anEventWithNoFreeSeatsLosesItsOldSet() {
		Event event = newEvent(newTenant(), true);
		newSeat(event, "A1", SeatStatus.SOLD);
		redis.opsForSet().add(keyOf(event), "leftover-id");

		load();

		assertThat(redis.hasKey(keyOf(event))).isFalse();
	}

	@Test
	void holdersSetHasExactlyTheBuyersWithAnActiveHold() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		User holder = newBuyer(tenant);
		User formerHolder = newBuyer(tenant);
		holds.save(new SeatHold(tenant.getId(), newSeat(event, "A1", SeatStatus.HELD).getId(), holder.getId(),
				Instant.now().plus(10, ChronoUnit.MINUTES)));
		SeatHold released = new SeatHold(tenant.getId(), newSeat(event, "A2", SeatStatus.AVAILABLE).getId(),
				formerHolder.getId(), Instant.now());
		ReflectionTestUtils.setField(released, "status", HoldStatus.RELEASED);
		holds.save(released);
		String holdersKey = HoldKeys.forEvent(tenant.getId(), event.getId());
		redis.opsForSet().add(holdersKey, "leftover-id");

		load();

		assertThat(redis.opsForSet().members(holdersKey)).containsExactly(holder.getId().toString());
	}

	@Test
	void aBuyerWhoPaidStillCountsAsAHolderAfterARestart() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		User paid = newBuyer(tenant);
		User expired = newBuyer(tenant);
		holds.save(newHold(tenant, newSeat(event, "A1", SeatStatus.SOLD), paid, HoldStatus.CONVERTED));
		holds.save(newHold(tenant, newSeat(event, "A2", SeatStatus.AVAILABLE), expired, HoldStatus.EXPIRED));
		String holdersKey = HoldKeys.forEvent(tenant.getId(), event.getId());

		load();

		assertThat(redis.opsForSet().members(holdersKey)).containsExactly(paid.getId().toString());
	}

	@Test
	void aBuyerWhoPaidCannotHoldASecondSeatAfterARestart() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant, true);
		User paid = newBuyer(tenant);
		holds.save(newHold(tenant, newSeat(event, "A1", SeatStatus.SOLD), paid, HoldStatus.CONVERTED));
		Seat free = newSeat(event, "A2", SeatStatus.AVAILABLE);
		load();

		assertThatThrownBy(() -> holdService.hold(new CurrentUser(paid.getId(), tenant.getId(), UserRole.BUYER),
				event.getId(), free.getId()))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.HOLD_ALREADY_EXISTS));
	}

	// Helpers

	private SeatHold newHold(Tenant tenant, Seat seat, User buyer, HoldStatus status) {
		SeatHold hold = new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
				Instant.now().plus(10, ChronoUnit.MINUTES));
		ReflectionTestUtils.setField(hold, "status", status);
		return hold;
	}

	private User newBuyer(Tenant tenant) {
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER, null));
	}

	private void load() {
		loader.load();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private Event newEvent(Tenant tenant, boolean onSale) {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall",
				Instant.now().plus(30, ChronoUnit.DAYS));
		if (onSale) {
			event.putOnSale();
		}
		return events.save(event);
	}

	private Seat newSeat(Event event, String label, SeatStatus status) {
		Seat seat = new Seat(event.getTenantId(), event.getId(), label, 5000);
		// Nothing in the app changes a seat's status yet, so the test sets it directly.
		ReflectionTestUtils.setField(seat, "status", status);
		return seats.save(seat);
	}

	private Set<String> freeSeats(Event event) {
		return redis.opsForSet().members(keyOf(event));
	}

	private static String keyOf(Event event) {
		return FreeSeatKeys.forEvent(event.getTenantId(), event.getId());
	}

	private static String idOf(Seat seat) {
		return seat.getId().toString();
	}
}
