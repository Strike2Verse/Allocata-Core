package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.allocata.core.waitlist.WaitlistEntryRepository;
import com.allocata.core.waitlist.WaitlistJoin;
import com.allocata.core.waitlist.WaitlistService;

/**
 * The waitlist is first come, first served, on a real PostgreSQL. Buyers who join one after
 * another get the places 1, 2, 3 and so on in that order. Buyers who join at the same moment end
 * up with places that have no gaps and no repeats. When someone leaves, the buyers behind move up
 * and the places stay without gaps. All data here is fake.
 *
 * <p>Every test commits real rows, because the joins run in several threads. So no test runs in
 * a transaction of its own, and each test cleans up after itself.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(WaitlistService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class WaitlistFifoTest {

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
	private WaitlistService waitlist;

	@Autowired
	private WaitlistEntryRepository entries;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Autowired
	private JdbcTemplate jdbc;

	@AfterEach
	void clean() {
		entries.deleteAll();
		seats.deleteAll();
		events.deleteAll();
		users.deleteAll();
		tenants.deleteAll();
	}

	@Test
	void buyersWhoJoinOneAfterAnotherGetPlacesInThatOrder() {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		List<CurrentUser> buyers = newBuyers(tenant, 10);

		List<Long> told = new ArrayList<>();
		for (CurrentUser buyer : buyers) {
			told.add(waitlist.join(buyer, event.getId()).position());
		}

		assertThat(told).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
		// Asking later gives the same places, still in the order of joining.
		assertThat(placesOf(buyers, event)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);
	}

	@Test
	void buyersWhoJoinAtTheSameMomentEndUpWithPlacesWithoutGapsOrRepeats() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		int count = 20;
		List<CurrentUser> buyers = newBuyers(tenant, count);

		// Every request waits at the gate and they all go together.
		CountDownLatch gate = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(8);
		List<Future<WaitlistJoin>> results = new ArrayList<>();
		for (CurrentUser buyer : buyers) {
			results.add(pool.submit(() -> {
				gate.await();
				return waitlist.join(buyer, event.getId());
			}));
		}
		gate.countDown();
		for (Future<WaitlistJoin> result : results) {
			assertThat(result.get(30, TimeUnit.SECONDS).created()).isTrue();
		}
		pool.shutdown();

		// Once everybody is in, each place from 1 to 20 is given to exactly one buyer.
		assertThat(entries.count()).isEqualTo(count);
		assertThat(placesOf(buyers, event)).containsExactlyInAnyOrderElementsOf(
				IntStream.rangeClosed(1, count).mapToObj(Long::valueOf).toList());
	}

	@Test
	void whenSomeoneLeavesTheBuyersBehindMoveUpWithoutGaps() {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		List<CurrentUser> buyers = newBuyers(tenant, 5);
		for (CurrentUser buyer : buyers) {
			waitlist.join(buyer, event.getId());
		}

		// The buyer in place 3 leaves. Cancelling is not built yet, so the status is set with plain SQL.
		jdbc.update("update waitlist_entries set status = 'CANCELLED' where event_id = ? and user_id = ?",
				event.getId(), buyers.get(2).userId());

		List<CurrentUser> staying = List.of(buyers.get(0), buyers.get(1), buyers.get(3), buyers.get(4));
		assertThat(placesOf(staying, event)).containsExactly(1L, 2L, 3L, 4L);
	}

	// Helpers

	private List<Long> placesOf(List<CurrentUser> buyers, Event event) {
		return buyers.stream().map(buyer -> waitlist.place(buyer, event.getId()).position()).toList();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "fifo-" + UUID.randomUUID().toString().substring(0, 8)));
	}

	private List<CurrentUser> newBuyers(Tenant tenant, int count) {
		return IntStream.range(0, count).mapToObj(i -> {
			User buyer = users.save(
					new User(tenant.getId(), "buyer-" + UUID.randomUUID() + "@example.com", UserRole.BUYER));
			return new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
		}).toList();
	}

	/** An event on sale whose two seats are both held, so no seat is free. */
	private Event soldOutEvent(Tenant tenant) {
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		event = events.save(event);
		for (String label : List.of("A1", "A2")) {
			Seat seat = new Seat(tenant.getId(), event.getId(), label, 5000);
			seat.hold();
			seats.save(seat);
		}
		return event;
	}
}
