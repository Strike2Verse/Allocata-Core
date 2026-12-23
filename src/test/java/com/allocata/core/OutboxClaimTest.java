package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * Checks the relay's claim query on a real PostgreSQL: it takes the oldest PENDING events,
 * and a second transaction that runs while the first still holds its rows gets other rows,
 * never the same ones. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class OutboxClaimTest {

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
	private OutboxEventRepository events;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private PlatformTransactionManager transactionManager;

	/** The tests commit real rows (the lock needs two real transactions), so clean up after each one. */
	@AfterEach
	void removeEvents() {
		events.deleteAll();
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void claimTakesTheOldestPendingEventsUpToTheLimit() throws InterruptedException {
		List<UUID> ids = saveEvents(5);

		List<UUID> claimed = new TransactionTemplate(transactionManager)
				.execute(status -> events.claimPending(3, Instant.now()).stream().map(OutboxEvent::getId).toList());

		assertThat(claimed).containsExactlyElementsOf(ids.subList(0, 3));
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void aSecondTransactionSkipsRowsTheFirstOneHolds() throws InterruptedException {
		saveEvents(4);
		TransactionTemplate first = new TransactionTemplate(transactionManager);
		TransactionTemplate second = new TransactionTemplate(transactionManager);
		// A new transaction means a new connection, so the two really compete for rows.
		second.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

		Set<UUID> firstClaimed = first.execute(status -> {
			Set<UUID> mine = ids(events.claimPending(2, Instant.now()));
			// The first transaction is still open and holds its 2 rows, so this one must get the other 2.
			Set<UUID> theirs = second.execute(inner -> ids(events.claimPending(2, Instant.now())));

			assertThat(mine).hasSize(2);
			assertThat(theirs).hasSize(2).doesNotContainAnyElementsOf(mine);
			return mine;
		});

		assertThat(firstClaimed).hasSize(2);
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void rowsAreFreeAgainWhenTheTransactionEnds() throws InterruptedException {
		saveEvents(2);
		TransactionTemplate transaction = new TransactionTemplate(transactionManager);

		Set<UUID> before = transaction.execute(status -> ids(events.claimPending(2, Instant.now())));
		Set<UUID> after = transaction.execute(status -> ids(events.claimPending(2, Instant.now())));

		// The first transaction only read the rows and ended, so the same rows can be claimed again.
		assertThat(before).hasSize(2);
		assertThat(after).isEqualTo(before);
	}

	private static Set<UUID> ids(List<OutboxEvent> claimed) {
		return claimed.stream().map(OutboxEvent::getId).collect(Collectors.toSet());
	}

	/** Saves PENDING events one after another, so their created_at order is the order of the returned ids. */
	private List<UUID> saveEvents(int count) throws InterruptedException {
		String slug = "claim-" + UUID.randomUUID().toString().substring(0, 8);
		UUID tenantId = tenants.save(new Tenant("Fake Arena " + slug, slug)).getId();
		List<UUID> ids = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			UUID aggregateId = UUID.randomUUID();
			ids.add(events.save(new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, aggregateId, "{}")).getId());
			Thread.sleep(5);
		}
		return ids;
	}
}
