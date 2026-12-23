package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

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

import com.allocata.core.queue.EventDeduplicator;

/**
 * Checks on a real PostgreSQL that an event is handled only once per consumer: a repeat is
 * skipped, another consumer still handles it, and work that fails leaves nothing behind, so it can
 * be tried again. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(EventDeduplicator.class)
@Testcontainers
class DuplicateEventTest {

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
	private EventDeduplicator deduplicator;

	@Autowired
	private JdbcTemplate jdbc;

	/** Some tests commit real rows, so clean up after each one. */
	@AfterEach
	void clean() {
		jdbc.update("DELETE FROM processed_events");
	}

	@Test
	void theSameEventTwiceForOneConsumerIsHandledOnce() {
		UUID eventId = UUID.randomUUID();
		AtomicInteger work = new AtomicInteger();

		boolean first = deduplicator.runOnce("fake-consumer", eventId, work::incrementAndGet);
		boolean second = deduplicator.runOnce("fake-consumer", eventId, work::incrementAndGet);

		assertThat(first).isTrue();
		assertThat(second).isFalse();
		assertThat(work.get()).isEqualTo(1);
	}

	@Test
	void anotherConsumerStillHandlesTheSameEvent() {
		UUID eventId = UUID.randomUUID();
		AtomicInteger work = new AtomicInteger();

		deduplicator.runOnce("first-consumer", eventId, work::incrementAndGet);
		boolean other = deduplicator.runOnce("second-consumer", eventId, work::incrementAndGet);

		assertThat(other).isTrue();
		assertThat(work.get()).isEqualTo(2);
	}

	@Test
	void differentEventsAreEachHandled() {
		AtomicInteger work = new AtomicInteger();

		deduplicator.runOnce("fake-consumer", UUID.randomUUID(), work::incrementAndGet);
		deduplicator.runOnce("fake-consumer", UUID.randomUUID(), work::incrementAndGet);

		assertThat(work.get()).isEqualTo(2);
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void workThatFailsLeavesNothingBehindAndCanBeTriedAgain() {
		UUID eventId = UUID.randomUUID();
		AtomicInteger work = new AtomicInteger();

		assertThatThrownBy(() -> deduplicator.runOnce("fake-consumer", eventId, () -> {
			work.incrementAndGet();
			throw new IllegalStateException("the work failed");
		})).isInstanceOf(IllegalStateException.class);
		Integer remembered = jdbc.queryForObject("SELECT count(*) FROM processed_events WHERE event_id = ?",
				Integer.class, eventId);
		boolean retry = deduplicator.runOnce("fake-consumer", eventId, work::incrementAndGet);

		// The failed try was rolled back, so the event was not remembered, and the retry did the work.
		assertThat(remembered).isZero();
		assertThat(retry).isTrue();
		assertThat(work.get()).isEqualTo(2);
	}
}
