package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxPublisher;
import com.allocata.core.outbox.OutboxRelay;
import com.allocata.core.outbox.OutboxRetryPolicy;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * Checks on a real PostgreSQL that the relay backs off: a failed event waits before its next try,
 * is tried again when it is due, and is marked FAILED after five failed attempts, while the other
 * events still go. The times are given to the relay, so the test never waits. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ OutboxRelay.class, OutboxRetryPolicy.class, OutboxRelayBackoffTest.PublisherConfig.class })
@Testcontainers
class OutboxRelayBackoffTest {

	// The relay's own "now" in these tests. The events were created earlier, so they are due at once.
	private static final Instant START = Instant.parse("2030-01-01T10:00:00Z");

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

	/** Remembers every call, and throws for the events it was told to fail. */
	static class FakePublisher implements OutboxPublisher {

		final List<UUID> calls = new ArrayList<>();
		final Set<UUID> failFor = new HashSet<>();

		@Override
		public void publish(OutboxEvent event) {
			calls.add(event.getId());
			if (failFor.contains(event.getId())) {
				throw new IllegalStateException("the broker is down");
			}
		}
	}

	@TestConfiguration
	static class PublisherConfig {
		@Bean
		FakePublisher fakePublisher() {
			return new FakePublisher();
		}
	}

	@Autowired
	private OutboxRelay relay;

	@Autowired
	private FakePublisher publisher;

	@Autowired
	private OutboxEventRepository events;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private JdbcTemplate jdbc;

	@BeforeEach
	void resetPublisher() {
		publisher.calls.clear();
		publisher.failFor.clear();
	}

	@Test
	void aFailedEventWaitsAndIsTriedAgainWhenItIsDue() {
		UUID id = saveEvent();
		publisher.failFor.add(id);

		// First failure: it waits 5 seconds.
		assertThat(relay.relayBatch(10, START)).isZero();
		assertThat(statusOf(id)).isEqualTo("PENDING");
		assertThat(attemptsOf(id)).isEqualTo(1);
		assertThat(nextAttemptOf(id)).isEqualTo(START.plusSeconds(5));

		// Four seconds later it is not due yet, so it is not even tried.
		assertThat(relay.relayBatch(10, START.plusSeconds(4))).isZero();
		assertThat(publisher.calls).hasSize(1);

		// At 5 seconds it is tried again, fails again, and now waits 10 seconds.
		assertThat(relay.relayBatch(10, START.plusSeconds(5))).isZero();
		assertThat(publisher.calls).hasSize(2);
		assertThat(attemptsOf(id)).isEqualTo(2);
		assertThat(nextAttemptOf(id)).isEqualTo(START.plusSeconds(15));
	}

	@Test
	void anEventThatRecoversIsSentWhenItIsDue() {
		UUID id = saveEvent();
		publisher.failFor.add(id);
		relay.relayBatch(10, START);

		// The broker is back by the time the event is due.
		publisher.failFor.clear();
		int sent = relay.relayBatch(10, START.plusSeconds(5));

		assertThat(sent).isEqualTo(1);
		assertThat(statusOf(id)).isEqualTo("SENT");
		assertThat(attemptsOf(id)).isEqualTo(1);
	}

	@Test
	void anEventIsMarkedFailedAfterFiveFailedAttemptsAndIsNotTriedAgain() {
		UUID id = saveEvent();
		publisher.failFor.add(id);

		// Each try comes after the wait: 5 s, 10 s, 20 s and 40 s.
		Instant now = START;
		for (int attempt = 1; attempt <= 5; attempt++) {
			relay.relayBatch(10, now);
			assertThat(attemptsOf(id)).isEqualTo(attempt);
			now = nextAttemptOf(id);
		}

		assertThat(statusOf(id)).isEqualTo("FAILED");
		assertThat(publisher.calls).hasSize(5);
		// Even much later, a FAILED event is not claimed again.
		assertThat(relay.relayBatch(10, START.plus(Duration.ofDays(1)))).isZero();
		assertThat(publisher.calls).hasSize(5);
	}

	@Test
	void aFailingEventDoesNotHoldUpTheOthers() {
		UUID bad = saveEvent();
		UUID good = saveEvent();
		publisher.failFor.add(bad);

		int sent = relay.relayBatch(10, START);

		assertThat(sent).isEqualTo(1);
		assertThat(statusOf(good)).isEqualTo("SENT");
		assertThat(statusOf(bad)).isEqualTo("PENDING");
	}

	private String statusOf(UUID id) {
		events.flush();
		return jdbc.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, id);
	}

	private int attemptsOf(UUID id) {
		events.flush();
		return jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE id = ?", Integer.class, id);
	}

	private Instant nextAttemptOf(UUID id) {
		events.flush();
		return jdbc.queryForObject("SELECT next_attempt_at FROM outbox_events WHERE id = ?", Timestamp.class, id)
				.toInstant();
	}

	private UUID saveEvent() {
		String slug = "backoff-" + UUID.randomUUID().toString().substring(0, 8);
		UUID tenantId = tenants.save(new Tenant("Fake Arena " + slug, slug)).getId();
		return events.saveAndFlush(new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), "{}"))
				.getId();
	}
}
