package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * Checks the rename of {@code events.venue} to {@code venue_name} while it is going on: the app writes and reads only
 * the new column, and the version before can still add events. Throwaway Postgres and Redis containers. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters" })
@Testcontainers
class VenueRenameTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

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
	private EventRepository events;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void theAppWritesOnlyTheNewColumn() {
		Event event = events.save(new Event(newTenant(), "Test Show", "Test Hall",
				Instant.now().plus(30, ChronoUnit.DAYS)));

		Map<String, Object> row = jdbc.queryForMap("SELECT venue, venue_name FROM events WHERE id = ?", event.getId());

		assertThat(row).containsEntry("venue", null).containsEntry("venue_name", "Test Hall");
		assertThat(events.findById(event.getId()).orElseThrow().getVenue()).isEqualTo("Test Hall");
	}

	@Test
	void theVersionBeforeCanStillAddEvents() {
		// What the version before this step sends: both columns.
		UUID id = jdbc.queryForObject("INSERT INTO events (tenant_id, name, venue, venue_name, starts_at) "
				+ "VALUES (?, 'Test Show', 'Test Hall', 'Test Hall', now() + interval '30 days') RETURNING id",
				UUID.class, newTenant());

		assertThat(events.findById(id).orElseThrow().getVenue()).isEqualTo("Test Hall");
	}

	@Test
	void anEventIsReadFromTheNewColumn() {
		// The two values differ only here, to show which one is read.
		UUID id = jdbc.queryForObject("INSERT INTO events (tenant_id, name, venue, venue_name, starts_at) "
				+ "VALUES (?, 'Test Show', 'Old Column Hall', 'New Column Hall', now() + interval '30 days') "
				+ "RETURNING id", UUID.class, newTenant());

		assertThat(events.findById(id).orElseThrow().getVenue()).isEqualTo("New Column Hall");
	}

	private UUID newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID())).getId();
	}
}
