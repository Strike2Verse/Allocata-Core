package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import com.allocata.core.seed.BenchSeedRunner;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Checks that the bench seed makes exactly the data of the speed test on an empty database:
 * 1 admin, 1000 buyers, and one event on sale with 5 free seats. It also checks that
 * running it again adds nothing and that it is never created without the bench profile.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("bench")
@Import({ BenchSeedRunner.class, BCryptPasswordEncoder.class })
@Testcontainers
class BenchSeedTest {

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
	private BenchSeedRunner seed;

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
	void seedCreatesOneTenantWithOneAdminAnd1000BuyersWithFakeEmails() {
		assertThat(tenants.findAll()).extracting(Tenant::getSlug).containsExactly("bench-arena");

		List<User> all = users.findAll();
		assertThat(all).hasSize(1001).allSatisfy(user -> assertThat(user.getEmail()).endsWith("@example.com"));
		assertThat(all).filteredOn(user -> user.getRole() == UserRole.ADMIN).hasSize(1);
		assertThat(all).filteredOn(user -> user.getRole() == UserRole.BUYER)
				.extracting(User::getEmail).doesNotHaveDuplicates()
				.contains("bench-buyer1@example.com", "bench-buyer1000@example.com");
	}

	@Test
	void everyUserHasABcryptHashOfTheBenchPassword() {
		assertThat(users.findAll()).allSatisfy(user -> {
			assertThat(user.getPasswordHash()).startsWith("$2").isNotEqualTo(BenchSeedRunner.BENCH_PASSWORD);
			assertThat(passwordEncoder.matches(BenchSeedRunner.BENCH_PASSWORD, user.getPasswordHash())).isTrue();
		});
	}

	@Test
	void thereIsOneEventOnSaleWithFiveAvailableSeats() {
		List<Event> all = events.findAll();
		assertThat(all).hasSize(1);
		assertThat(all.get(0).getStatus()).isEqualTo(EventStatus.ON_SALE);

		List<Seat> eventSeats = seats.findByEventIdOrderByLabel(all.get(0).getId());
		assertThat(eventSeats).extracting(Seat::getLabel).containsExactly("A1", "A2", "A3", "A4", "A5");
		assertThat(eventSeats).allSatisfy(seat -> assertThat(seat.getStatus()).isEqualTo(SeatStatus.AVAILABLE));
	}

	@Test
	void runningTheSeedAgainAddsNothing() {
		seed.afterSingletonsInstantiated();

		assertThat(tenants.count()).isEqualTo(1);
		assertThat(users.count()).isEqualTo(1001);
		assertThat(events.count()).isEqualTo(1);
		assertThat(seats.count()).isEqualTo(5);
	}

	@Test
	void seedIsNotCreatedWithoutTheBenchProfile() {
		// A small Spring context with no profile and no database: the seed must not exist.
		new ApplicationContextRunner()
				.withUserConfiguration(BenchSeedRunner.class)
				.run(context -> assertThat(context).doesNotHaveBean(BenchSeedRunner.class));
	}
}
