package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxStatus;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks the outbox writer on a real PostgreSQL: the event is saved as PENDING with valid JSON,
 * the writer refuses to run outside a transaction, and a transaction that is rolled back leaves
 * no event behind. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ OutboxWriter.class, OutboxWriterTest.JsonConfig.class })
@Testcontainers
class OutboxWriterTest {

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

	/** A sliced data test has no Jackson setup, so the writer gets a plain one. */
	@TestConfiguration
	static class JsonConfig {
		@Bean
		JsonMapper jsonMapper() {
			return JsonMapper.builder().build();
		}
	}

	@Autowired
	private OutboxWriter writer;

	@Autowired
	private OutboxEventRepository events;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private JsonMapper json;

	@Test
	void eventIsSavedAsPendingWithValidJson() {
		UUID tenantId = newTenant();
		UUID holdId = UUID.randomUUID();
		Instant endsAt = Instant.parse("2030-01-01T10:00:00Z");

		// The test itself runs in a transaction, so the writer is allowed to run.
		OutboxEvent saved = writer.add(tenantId, OutboxEventTypes.HOLD_CREATED, holdId, payload(holdId, endsAt));
		events.flush();

		OutboxEvent found = events.findById(saved.getId()).orElseThrow();
		assertThat(found.getStatus()).isEqualTo(OutboxStatus.PENDING);
		assertThat(found.getAttempts()).isZero();
		assertThat(found.getTenantId()).isEqualTo(tenantId);
		assertThat(found.getEventType()).isEqualTo("HOLD_CREATED");
		assertThat(found.getAggregateId()).isEqualTo(holdId);

		JsonNode body = json.readTree(found.getPayload());
		assertThat(body.get("hold_id").asString()).isEqualTo(holdId.toString());
		assertThat(body.get("ends_at").asString()).isEqualTo("2030-01-01T10:00:00Z");
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void writingOutsideATransactionIsRefused() {
		UUID holdId = UUID.randomUUID();

		assertThatThrownBy(() -> writer.add(UUID.randomUUID(), OutboxEventTypes.HOLD_CREATED, holdId,
				payload(holdId, Instant.now())))
				.isInstanceOf(IllegalTransactionStateException.class);

		assertThat(eventsAbout(holdId)).isEmpty();
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void aRolledBackTransactionLeavesNoEvent() {
		UUID tenantId = newTenant();
		UUID holdId = UUID.randomUUID();
		TransactionTemplate transaction = new TransactionTemplate(transactionManager);

		// The change fails after the event was written, so the event must go with it.
		assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
			writer.add(tenantId, OutboxEventTypes.HOLD_CREATED, holdId, payload(holdId, Instant.now()));
			throw new IllegalStateException("the change failed");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(eventsAbout(holdId)).isEmpty();
	}

	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	void aCommittedTransactionKeepsTheEvent() {
		UUID tenantId = newTenant();
		UUID holdId = UUID.randomUUID();
		TransactionTemplate transaction = new TransactionTemplate(transactionManager);

		transaction.executeWithoutResult(status ->
				writer.add(tenantId, OutboxEventTypes.HOLD_CREATED, holdId, payload(holdId, Instant.now())));

		assertThat(eventsAbout(holdId)).hasSize(1)
				.allSatisfy(event -> assertThat(event.getStatus()).isEqualTo(OutboxStatus.PENDING));
	}

	private List<OutboxEvent> eventsAbout(UUID aggregateId) {
		return events.findAll().stream().filter(event -> event.getAggregateId().equals(aggregateId)).toList();
	}

	private UUID newTenant() {
		String slug = "outbox-" + UUID.randomUUID().toString().substring(0, 8);
		return tenants.save(new Tenant("Fake Arena " + slug, slug)).getId();
	}

	private static Map<String, Object> payload(UUID holdId, Instant endsAt) {
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("hold_id", holdId);
		payload.put("ends_at", endsAt);
		return payload;
	}
}
