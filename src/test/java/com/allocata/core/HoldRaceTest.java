package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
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
 * Many buyers asking for seats at the same moment, through the real hold service, on throwaway
 * Postgres and Redis containers. Every test makes its own tenant. All data is fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@Testcontainers
class HoldRaceTest {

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
	private HoldService holdService;

	@Autowired
	private FreeSeatLoader loader;

	@Autowired
	private StringRedisTemplate redis;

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

	@Test
	void aThousandBuyersOnFiveSeatsGiveExactlyFiveHolds() throws Exception {
		Tenant tenant = newTenant();
		Event event = newOnSaleEvent(tenant);
		List<Seat> fiveSeats = newSeats(event, 5);
		List<User> buyers = newBuyers(tenant, 1000);
		load();

		// The buyers are spread over the seats, so 200 of them want each one.
		List<Request> requests = new ArrayList<>(buyers.size());
		for (int i = 0; i < buyers.size(); i++) {
			requests.add(new Request(buyers.get(i), fiveSeats.get(i % fiveSeats.size())));
		}

		List<Outcome> outcomes = fireTogether(event, requests);

		List<Outcome> winners = outcomes.stream().filter(outcome -> outcome.error() == null).toList();
		assertThat(winners).hasSize(5);
		assertThat(outcomes).filteredOn(outcome -> outcome.error() == ErrorCode.SEATS_SOLD_OUT).hasSize(995);

		// The database: one active hold on every seat, and every seat marked HELD.
		assertThat(activeHolds(tenant)).extracting(SeatHold::getSeatId)
				.containsExactlyInAnyOrderElementsOf(fiveSeats.stream().map(Seat::getId).toList());
		assertThat(fiveSeats).allSatisfy(seat -> assertThat(statusOf(seat)).isEqualTo(SeatStatus.HELD));

		// Redis: nothing left to claim, and the holders are exactly the winners.
		assertThat(freeSeats(event)).isEmpty();
		assertThat(holders(event)).containsExactlyInAnyOrderElementsOf(
				winners.stream().map(winner -> winner.buyerId().toString()).toList());
	}

	@Test
	void oneBuyerAskingForManySeatsAtOnceGetsExactlyOne() throws Exception {
		Tenant tenant = newTenant();
		Event event = newOnSaleEvent(tenant);
		List<Seat> fiftySeats = newSeats(event, 50);
		User buyer = newBuyers(tenant, 1).getFirst();
		load();

		// Every request is for a different free seat, so only the one-seat rule can stop them.
		List<Outcome> outcomes = fireTogether(event,
				fiftySeats.stream().map(seat -> new Request(buyer, seat)).toList());

		assertThat(outcomes).filteredOn(outcome -> outcome.error() == null).hasSize(1);
		assertThat(outcomes).filteredOn(outcome -> outcome.error() == ErrorCode.HOLD_ALREADY_EXISTS).hasSize(49);

		// The database: one hold, and only that seat is HELD.
		List<SeatHold> active = activeHolds(tenant);
		assertThat(active).hasSize(1);
		UUID heldSeatId = active.getFirst().getSeatId();
		assertThat(fiftySeats).allSatisfy(seat -> assertThat(statusOf(seat))
				.isEqualTo(seat.getId().equals(heldSeatId) ? SeatStatus.HELD : SeatStatus.AVAILABLE));

		// Redis: the other 49 seats are still free for other buyers.
		assertThat(freeSeats(event)).containsExactlyInAnyOrderElementsOf(fiftySeats.stream()
				.map(Seat::getId)
				.filter(id -> !id.equals(heldSeatId))
				.map(UUID::toString)
				.toList());
		assertThat(holders(event)).containsExactly(buyer.getId().toString());
	}

	@Test
	void manyBuyersOnRandomSeatsNeverBreakTheRules() throws Exception {
		Tenant tenant = newTenant();
		Event event = newOnSaleEvent(tenant);
		List<Seat> twentySeats = newSeats(event, 20);
		List<User> buyers = newBuyers(tenant, 100);
		load();

		// A fixed seed gives the same requests on every run. Who wins still depends on timing.
		Random random = new Random(42);
		List<Request> requests = new ArrayList<>(500);
		for (int i = 0; i < 500; i++) {
			requests.add(new Request(buyers.get(random.nextInt(buyers.size())),
					twentySeats.get(random.nextInt(twentySeats.size()))));
		}

		List<Outcome> outcomes = fireTogether(event, requests);

		// Who wins is unknown, so these are the rules that must hold whoever it is.
		assertThat(outcomes).extracting(Outcome::error)
				.containsOnly(null, ErrorCode.SEATS_SOLD_OUT, ErrorCode.HOLD_ALREADY_EXISTS);
		List<UUID> winners = outcomes.stream()
				.filter(outcome -> outcome.error() == null)
				.map(Outcome::buyerId)
				.toList();
		assertThat(winners).isNotEmpty().hasSizeLessThanOrEqualTo(twentySeats.size()).doesNotHaveDuplicates();

		// The database: one hold per winner, no seat held twice, and HELD exactly where there is a hold.
		List<SeatHold> active = activeHolds(tenant);
		assertThat(active).extracting(SeatHold::getUserId).containsExactlyInAnyOrderElementsOf(winners);
		assertThat(active).extracting(SeatHold::getSeatId).doesNotHaveDuplicates();
		Set<UUID> heldSeatIds = active.stream().map(SeatHold::getSeatId).collect(Collectors.toSet());
		assertThat(twentySeats).allSatisfy(seat -> assertThat(statusOf(seat))
				.isEqualTo(heldSeatIds.contains(seat.getId()) ? SeatStatus.HELD : SeatStatus.AVAILABLE));

		// Redis agrees: the free set is the seats without a hold, and the holders are the winners.
		assertThat(freeSeats(event)).containsExactlyInAnyOrderElementsOf(twentySeats.stream()
				.map(Seat::getId)
				.filter(id -> !heldSeatIds.contains(id))
				.map(UUID::toString)
				.toList());
		assertThat(holders(event))
				.containsExactlyInAnyOrderElementsOf(winners.stream().map(UUID::toString).toList());
	}

	@Test
	void anUpdateFromAnOldCopyOfASeatIsRejected() {
		Event event = newOnSaleEvent(newTenant());
		Seat seat = newSeats(event, 1).getFirst();

		// Two copies read before either one saves, as two requests arriving together would.
		Seat first = seats.findById(seat.getId()).orElseThrow();
		Seat second = seats.findById(seat.getId()).orElseThrow();

		first.hold();
		seats.save(first);
		second.hold();

		// The second copy still has the old version, so its update matches no row.
		assertThatThrownBy(() -> seats.save(second)).isInstanceOf(OptimisticLockingFailureException.class);
		Seat stored = seats.findById(seat.getId()).orElseThrow();
		assertThat(stored.getVersion()).isEqualTo(seat.getVersion() + 1);
		assertThat(stored.getStatus()).isEqualTo(SeatStatus.HELD);
	}

	@Test
	void anUpdateFromAnOldCopyOfAnEventIsRejected() {
		Event draft = events.save(new Event(newTenant().getId(), "Test Show", "Test Hall",
				Instant.now().plus(30, ChronoUnit.DAYS)));

		// Two admins read the same draft before either one saves.
		Event first = events.findById(draft.getId()).orElseThrow();
		Event second = events.findById(draft.getId()).orElseThrow();

		first.putOnSale();
		events.save(first);
		second.putOnSale();

		assertThatThrownBy(() -> events.save(second)).isInstanceOf(OptimisticLockingFailureException.class);
		assertThat(events.findById(draft.getId()).orElseThrow().getVersion()).isEqualTo(draft.getVersion() + 1);
	}

	// Running the race

	private record Request(User buyer, Seat seat) {
	}

	/** What one buyer got. The error is null when the seat was held. */
	private record Outcome(UUID buyerId, ErrorCode error) {
	}

	/**
	 * Gives every request its own virtual thread, holds them all at a gate, then opens it, so
	 * they really compete. Any unexpected exception fails the test.
	 */
	private List<Outcome> fireTogether(Event event, List<Request> requests) throws Exception {
		CountDownLatch ready = new CountDownLatch(requests.size());
		CountDownLatch go = new CountDownLatch(1);
		List<Future<Outcome>> futures = new ArrayList<>(requests.size());
		List<Outcome> outcomes = new ArrayList<>(requests.size());

		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			for (Request request : requests) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					assertThat(go.await(30, TimeUnit.SECONDS)).isTrue();
					return attempt(event, request);
				}));
			}
			assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
			go.countDown();
			for (Future<Outcome> future : futures) {
				outcomes.add(future.get(60, TimeUnit.SECONDS));
			}
		}
		return outcomes;
	}

	private Outcome attempt(Event event, Request request) {
		UUID buyerId = request.buyer().getId();
		CurrentUser user = new CurrentUser(buyerId, event.getTenantId(), UserRole.BUYER);
		try {
			holdService.hold(user, event.getId(), request.seat().getId());
			return new Outcome(buyerId, null);
		}
		catch (ApiException e) {
			return new Outcome(buyerId, e.code());
		}
	}

	// Shared setup

	private void load() {
		loader.load();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private Event newOnSaleEvent(Tenant tenant) {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall",
				Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return events.save(event);
	}

	private List<Seat> newSeats(Event event, int count) {
		List<Seat> created = new ArrayList<>(count);
		for (int i = 1; i <= count; i++) {
			created.add(new Seat(event.getTenantId(), event.getId(), "A" + i, 5000));
		}
		return seats.saveAll(created);
	}

	private List<User> newBuyers(Tenant tenant, int count) {
		List<User> created = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			created.add(new User(tenant.getId(), "buyer" + i + "@example.com", UserRole.BUYER));
		}
		return users.saveAll(created);
	}

	// Looking at the result

	private List<SeatHold> activeHolds(Tenant tenant) {
		return holds.findAll().stream()
				.filter(hold -> hold.getTenantId().equals(tenant.getId()) && hold.getStatus() == HoldStatus.ACTIVE)
				.toList();
	}

	private SeatStatus statusOf(Seat seat) {
		return seats.findById(seat.getId()).orElseThrow().getStatus();
	}

	private Set<String> freeSeats(Event event) {
		return redis.opsForSet().members(FreeSeatKeys.forEvent(event.getTenantId(), event.getId()));
	}

	private Set<String> holders(Event event) {
		return redis.opsForSet().members(HoldKeys.forEvent(event.getTenantId(), event.getId()));
	}
}
