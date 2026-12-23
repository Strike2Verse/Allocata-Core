package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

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
 * Checks the relay on a real PostgreSQL with a fake publisher: sent events become SENT and are not
 * taken again, the batch size is respected, and an event that fails stays PENDING with one more
 * attempt while the others still go. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ OutboxRelay.class, OutboxRetryPolicy.class, OutboxRelayTest.PublisherConfig.class })
@Testcontainers
class OutboxRelayTest {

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

	/** Remembers what it was given, and throws for the events it was told to fail. */
	static class FakePublisher implements OutboxPublisher {

		final List<UUID> published = new ArrayList<>();
		final Set<UUID> failFor = new HashSet<>();

		@Override
		public void publish(OutboxEvent event) {
			if (failFor.contains(event.getId())) {
				throw new IllegalStateException("the broker is down");
			}
			published.add(event.getId());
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
		publisher.published.clear();
		publisher.failFor.clear();
	}

	@Test
	void pendingEventsAreSentInOrderAndMarkedSent() throws InterruptedException {
		List<UUID> ids = saveEvents(3);

		int sent = relay.relayBatch(10);

		assertThat(sent).isEqualTo(3);
		assertThat(publisher.published).containsExactlyElementsOf(ids);
		ids.forEach(id -> assertThat(statusOf(id)).isEqualTo("SENT"));
	}

	@Test
	void aSentEventIsNotSentAgain() throws InterruptedException {
		saveEvents(2);

		int first = relay.relayBatch(10);
		int second = relay.relayBatch(10);

		assertThat(first).isEqualTo(2);
		assertThat(second).isZero();
		assertThat(publisher.published).hasSize(2);
	}

	@Test
	void onlyOneBatchIsSentAtATime() throws InterruptedException {
		List<UUID> ids = saveEvents(3);

		int sent = relay.relayBatch(2);

		assertThat(sent).isEqualTo(2);
		assertThat(statusOf(ids.get(0))).isEqualTo("SENT");
		assertThat(statusOf(ids.get(1))).isEqualTo("SENT");
		assertThat(statusOf(ids.get(2))).isEqualTo("PENDING");
	}

	@Test
	void aFailingEventStaysPendingWithOneMoreAttemptAndTheOthersStillGo() throws InterruptedException {
		List<UUID> ids = saveEvents(3);
		publisher.failFor.add(ids.get(1));

		int sent = relay.relayBatch(10);

		assertThat(sent).isEqualTo(2);
		assertThat(statusOf(ids.get(0))).isEqualTo("SENT");
		assertThat(statusOf(ids.get(1))).isEqualTo("PENDING");
		assertThat(attemptsOf(ids.get(1))).isEqualTo(1);
		assertThat(attemptsOf(ids.get(0))).isZero();
		assertThat(statusOf(ids.get(2))).isEqualTo("SENT");
	}

	private String statusOf(UUID id) {
		events.flush();
		return jdbc.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, id);
	}

	private int attemptsOf(UUID id) {
		events.flush();
		return jdbc.queryForObject("SELECT attempts FROM outbox_events WHERE id = ?", Integer.class, id);
	}

	/** Saves PENDING events one after another, so their created_at order is the order of the returned ids. */
	private List<UUID> saveEvents(int count) throws InterruptedException {
		String slug = "relay-" + UUID.randomUUID().toString().substring(0, 8);
		UUID tenantId = tenants.save(new Tenant("Fake Arena " + slug, slug)).getId();
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			UUID aggregateId = UUID.randomUUID();
			ids.add(events.saveAndFlush(
					new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, aggregateId, "{}")).getId());
			Thread.sleep(5);
		}
		return ids;
	}
}
