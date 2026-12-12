package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.event.EventStatus;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.seed.DemoSeedRunner;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Checks that the demo seed loads on an empty database, follows the database rules,
 * adds nothing when run again, and is never created without the demo profile.
 * Spring runs the seed once when the test context starts, like the real app does.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("demo")
@Import({ DemoSeedRunner.class, BCryptPasswordEncoder.class })
@Testcontainers
class DemoSeedTest {

	private static final List<String> SEAT_LABELS = List.of(
			"A1", "A2", "A3", "A4", "A5", "B1", "B2", "B3", "B4", "B5");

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
	private DemoSeedRunner seed;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Autowired
	private PasswordEncoder passwordEncoder;

	@Test
	void seedCreatesBothDemoTenants() {
		assertThat(tenants.findAll()).extracting(Tenant::getSlug)
				.containsExactlyInAnyOrder("demo-arena", "demo-theatre");
	}

	@Test
	void eachTenantHasOneAdminAndThreeBuyersWithFakeEmails() {
		for (Tenant tenant : tenants.findAll()) {
			List<User> tenantUsers = users.findAll().stream()
					.filter(user -> user.getTenantId().equals(tenant.getId()))
					.toList();

			assertThat(tenantUsers).filteredOn(user -> user.getRole() == UserRole.ADMIN).hasSize(1);
			assertThat(tenantUsers).filteredOn(user -> user.getRole() == UserRole.BUYER).hasSize(3);
			assertThat(tenantUsers).allSatisfy(user -> assertThat(user.getEmail()).endsWith("@example.com"));
		}
	}

	@Test
	void everyDemoUserHasABcryptHashOfTheDemoPassword() {
		assertThat(users.findAll()).isNotEmpty().allSatisfy(user -> {
			assertThat(user.getPasswordHash()).startsWith("$2").isNotEqualTo(DemoSeedRunner.DEMO_PASSWORD);
			assertThat(passwordEncoder.matches(DemoSeedRunner.DEMO_PASSWORD, user.getPasswordHash())).isTrue();
		});
	}

	@Test
	void eachTenantHasOneDraftAndOneOnSaleEventInTheFuture() {
		for (Tenant tenant : tenants.findAll()) {
			List<Event> tenantEvents = events.findAll().stream()
					.filter(event -> event.getTenantId().equals(tenant.getId()))
					.toList();

			assertThat(tenantEvents).extracting(Event::getStatus)
					.containsExactlyInAnyOrder(EventStatus.DRAFT, EventStatus.ON_SALE);
			assertThat(tenantEvents).allSatisfy(event -> assertThat(event.getStartsAt()).isAfter(Instant.now()));
		}
	}

	@Test
	void eachEventHasTenAvailableSeatsWithRowPrices() {
		for (Event event : events.findAll()) {
			List<Seat> eventSeats = seats.findByEventIdOrderByLabel(event.getId());

			assertThat(eventSeats).extracting(Seat::getLabel).containsExactlyElementsOf(SEAT_LABELS);
			assertThat(eventSeats).allSatisfy(seat -> {
				assertThat(seat.getStatus()).isEqualTo(SeatStatus.AVAILABLE);
				assertThat(seat.getTenantId()).isEqualTo(event.getTenantId());
				assertThat(seat.getPriceCents()).isEqualTo(seat.getLabel().startsWith("A") ? 5000 : 3000);
			});
		}
	}

	@Test
	void runningTheSeedAgainAddsNothing() {
		long tenantCount = tenants.count();
		long userCount = users.count();
		long eventCount = events.count();
		long seatCount = seats.count();

		seed.run(new DefaultApplicationArguments());

		assertThat(tenants.count()).isEqualTo(tenantCount).isEqualTo(2);
		assertThat(users.count()).isEqualTo(userCount).isEqualTo(8);
		assertThat(events.count()).isEqualTo(eventCount).isEqualTo(4);
		assertThat(seats.count()).isEqualTo(seatCount).isEqualTo(40);
	}

	@Test
	void seedIsNotCreatedWithoutTheDemoProfile() {
		// A small Spring context with no profile and no database: the seed must not exist.
		new ApplicationContextRunner()
				.withUserConfiguration(DemoSeedRunner.class)
				.run(context -> assertThat(context).doesNotHaveBean(DemoSeedRunner.class));
	}
}
