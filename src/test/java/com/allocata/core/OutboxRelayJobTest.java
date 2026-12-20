package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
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

import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * The scheduled relay on throwaway Postgres and Redis containers: pending events become SENT
 * without anyone calling the relay by hand. The delay is short here so the test does not wait
 * long. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.outbox.relay-delay=200ms", "allocata.outbox.batch-size=2" })
@Testcontainers
class OutboxRelayJobTest {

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
	private OutboxEventRepository events;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private JdbcTemplate jdbc;

	@AfterEach
	void removeEvents() {
		events.deleteAll();
	}

	@Test
	void pendingEventsAreSentByTheJobAloneAndMoreThanOneBatchIsEmptied() {
		String slug = "job-" + UUID.randomUUID().toString().substring(0, 8);
		UUID tenantId = tenants.save(new Tenant("Fake Arena " + slug, slug)).getId();
		// 5 events with a batch size of 2: one run has to take three batches.
		for (int i = 0; i < 5; i++) {
			events.save(new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), "{}"));
		}

		Awaitility.await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
			List<String> statuses = jdbc.queryForList("SELECT status FROM outbox_events", String.class);
			assertThat(statuses).hasSize(5).containsOnly("SENT");
		});
	}
}
