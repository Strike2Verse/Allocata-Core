package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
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
 * Four relays run at the same moment on a real PostgreSQL, each in its own transaction and thread.
 * Every event must be published exactly once. The publisher is slow on purpose, so each relay holds
 * its rows for a while and the others really have to skip them. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ OutboxRelay.class, OutboxRetryPolicy.class, OutboxRelayRaceTest.PublisherConfig.class })
@Testcontainers
class OutboxRelayRaceTest {

	private static final int EVENTS = 20;
	private static final int RELAYS = 4;
	private static final int BATCH_SIZE = 5;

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

	/** Safe to call from many threads. Counts every call, and how many were running at once. */
	static class SlowPublisher implements OutboxPublisher {

		final ConcurrentLinkedQueue<UUID> published = new ConcurrentLinkedQueue<>();
		final AtomicInteger running = new AtomicInteger();
		final AtomicInteger mostRunningAtOnce = new AtomicInteger();

		@Override
		public void publish(OutboxEvent event) {
			int now = running.incrementAndGet();
			mostRunningAtOnce.accumulateAndGet(now, Math::max);
			try {
				Thread.sleep(40);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
			published.add(event.getId());
			running.decrementAndGet();
		}
	}

	@TestConfiguration
	static class PublisherConfig {
		@Bean
		SlowPublisher slowPublisher() {
			return new SlowPublisher();
		}
	}

	@Autowired
	private OutboxRelay relay;

	@Autowired
	private SlowPublisher publisher;

	@Autowired
	private OutboxEventRepository events;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private JdbcTemplate jdbc;

	/** The test commits real rows (the locks need real transactions), so clean up after it. */
	@AfterEach
	void removeEvents() {
		events.deleteAll();
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void fourRelaysAtTheSameMomentPublishEveryEventExactlyOnce() throws Exception {
		String slug = "race-" + UUID.randomUUID().toString().substring(0, 8);
		UUID tenantId = tenants.save(new Tenant("Fake Arena " + slug, slug)).getId();
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < EVENTS; i++) {
			ids.add(events.save(new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), "{}"))
					.getId());
		}

		// Every relay waits at the gate, so they all start together.
		CountDownLatch gate = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(RELAYS);
		List<Future<Integer>> relays = new ArrayList<>();
		for (int i = 0; i < RELAYS; i++) {
			relays.add(pool.submit(() -> {
				gate.await();
				int sent = 0;
				int batch;
				while ((batch = relay.relayBatch(BATCH_SIZE)) > 0) {
					sent += batch;
				}
				return sent;
			}));
		}
		gate.countDown();
		int sentInTotal = 0;
		for (Future<Integer> relayRun : relays) {
			sentInTotal += relayRun.get(30, TimeUnit.SECONDS);
		}
		pool.shutdown();
		pool.awaitTermination(5, TimeUnit.SECONDS);

		// Every event was sent once: no event twice, none missed.
		assertThat(sentInTotal).isEqualTo(EVENTS);
		assertThat(publisher.published).hasSize(EVENTS).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(ids);
		assertThat(jdbc.queryForList("SELECT status FROM outbox_events", String.class))
				.hasSize(EVENTS).containsOnly("SENT");
		// The relays really overlapped, so the skipping was tested and not a lucky turn-taking.
		assertThat(publisher.mostRunningAtOnce.get()).isGreaterThan(1);
	}
}
