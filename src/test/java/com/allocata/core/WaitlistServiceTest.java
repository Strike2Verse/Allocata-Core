package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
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
import com.allocata.core.waitlist.WaitlistStatus;

/**
 * Joining a waitlist on a real PostgreSQL: a buyer joins only when the event is on sale and every
 * seat is taken, asking twice gives one entry and the same place, places follow the order of
 * joining, and another tenant's event cannot be reached. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(WaitlistService.class)
@Testcontainers
class WaitlistServiceTest {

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

	/** One test commits real rows, so clean up after each one. */
	@AfterEach
	void clean() {
		entries.deleteAll();
		seats.deleteAll();
		events.deleteAll();
		users.deleteAll();
		tenants.deleteAll();
	}

	@Test
	void aBuyerJoinsWhenEverySeatIsTaken() {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		CurrentUser buyer = newBuyer(tenant);

		WaitlistJoin joined = waitlist.join(buyer, event.getId());

		assertThat(joined.created()).isTrue();
		assertThat(joined.position()).isEqualTo(1);
		assertThat(joined.entry().getStatus()).isEqualTo(WaitlistStatus.WAITING);
		assertThat(joined.entry().getUserId()).isEqualTo(buyer.userId());
		assertThat(joined.entry().getEventId()).isEqualTo(event.getId());
	}

	@Test
	void aBuyerIsRefusedWhileASeatIsFree() {
		Tenant tenant = newTenant();
		Event event = onSaleEvent(tenant);
		seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		CurrentUser buyer = newBuyer(tenant);

		assertThatThrownBy(() -> waitlist.join(buyer, event.getId())).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.code()).isEqualTo(ErrorCode.SEATS_AVAILABLE));

		assertThat(entries.count()).isZero();
	}

	@Test
	void aBuyerIsRefusedWhenTheEventIsNotOnSale() {
		Tenant tenant = newTenant();
		Event draft = events.save(new Event(tenant.getId(), "Fake Show", "Fake Hall",
				Instant.now().plus(30, ChronoUnit.DAYS)));
		Seat seat = new Seat(tenant.getId(), draft.getId(), "A1", 5000);
		seat.hold();
		seats.save(seat);
		CurrentUser buyer = newBuyer(tenant);

		assertThatThrownBy(() -> waitlist.join(buyer, draft.getId())).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));
	}

	@Test
	void askingTwiceGivesOneEntryAndTheSamePlace() {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		CurrentUser buyer = newBuyer(tenant);

		WaitlistJoin first = waitlist.join(buyer, event.getId());
		WaitlistJoin second = waitlist.join(buyer, event.getId());

		assertThat(first.created()).isTrue();
		assertThat(second.created()).isFalse();
		assertThat(second.entry().getId()).isEqualTo(first.entry().getId());
		assertThat(second.position()).isEqualTo(first.position());
		assertThat(entries.count()).isEqualTo(1);
	}

	@Test
	void placesFollowTheOrderOfJoining() {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		CurrentUser first = newBuyer(tenant);
		CurrentUser second = newBuyer(tenant);

		long firstPlace = waitlist.join(first, event.getId()).position();
		long secondPlace = waitlist.join(second, event.getId()).position();

		assertThat(firstPlace).isEqualTo(1);
		assertThat(secondPlace).isEqualTo(2);
		// Asking again does not move anyone.
		assertThat(waitlist.join(first, event.getId()).position()).isEqualTo(1);
	}

	@Test
	void anEventOfAnotherTenantCannotBeReached() {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		CurrentUser stranger = newBuyer(newTenant());

		assertThatThrownBy(() -> waitlist.join(stranger, event.getId())).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));

		assertThat(entries.count()).isZero();
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void theSameBuyerJoiningAtTheSameMomentGetsOneEntry() throws Exception {
		Tenant tenant = newTenant();
		Event event = soldOutEvent(tenant);
		CurrentUser buyer = newBuyer(tenant);

		// Both requests wait at the gate and go together, like a buyer double-clicking.
		CountDownLatch gate = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		List<Future<WaitlistJoin>> results = List.of(
				pool.submit(() -> {
					gate.await();
					return waitlist.join(buyer, event.getId());
				}),
				pool.submit(() -> {
					gate.await();
					return waitlist.join(buyer, event.getId());
				}));
		gate.countDown();
		WaitlistJoin one = results.get(0).get(20, TimeUnit.SECONDS);
		WaitlistJoin other = results.get(1).get(20, TimeUnit.SECONDS);
		pool.shutdown();

		// Whichever got there first created it, and both are told the same entry and place.
		assertThat(one.entry().getId()).isEqualTo(other.entry().getId());
		assertThat(one.position()).isEqualTo(1);
		assertThat(other.position()).isEqualTo(1);
		assertThat(List.of(one.created(), other.created())).containsExactlyInAnyOrder(true, false);
		assertThat(entries.count()).isEqualTo(1);
	}

	// Helpers

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "wait-" + UUID.randomUUID().toString().substring(0, 8)));
	}

	private CurrentUser newBuyer(Tenant tenant) {
		User buyer = users.save(new User(tenant.getId(), "buyer-" + UUID.randomUUID() + "@example.com", UserRole.BUYER));
		return new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER);
	}

	private Event onSaleEvent(Tenant tenant) {
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return events.save(event);
	}

	/** An event on sale whose two seats are both held. */
	private Event soldOutEvent(Tenant tenant) {
		Event event = onSaleEvent(tenant);
		for (String label : List.of("A1", "A2")) {
			Seat seat = new Seat(tenant.getId(), event.getId(), label, 5000);
			seat.hold();
			seats.save(seat);
		}
		return event;
	}
}
