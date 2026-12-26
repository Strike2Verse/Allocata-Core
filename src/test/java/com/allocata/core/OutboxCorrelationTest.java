package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.logging.LogContext;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * The outbox keeps the correlation id and trace id of whatever wrote the event: a request, a scheduled run, or
 * nothing. Real requests with a real token, and writes by hand, on throwaway Postgres and Redis containers. The
 * relay and the consumer are not involved yet. Every test makes its own tenant. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		// Keep the jobs out of the way: they would change events and log under these tests.
		"allocata.settlement.initial-delay=1h", "allocata.reconciliation.initial-delay=1h",
		"allocata.holds.sweep-delay=1h" })
@AutoConfigureMockMvc
@Testcontainers
class OutboxCorrelationTest {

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
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	@Autowired
	private FreeSeatLoader loader;

	@Autowired
	private OutboxWriter writer;

	@Autowired
	private OutboxEventRepository outbox;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@BeforeEach
	@AfterEach
	void emptyLoggingContext() {
		MDC.remove("correlationId");
		MDC.remove("traceId");
	}

	@Test
	void anEventWrittenByARequestKeepsTheIdsOfTheRequest() throws Exception {
		Tenant tenant = newTenant();
		String correlationId = "outbox-test-" + UUID.randomUUID();
		String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";

		hold(tenant, correlationId, "00-" + traceId + "-00f067aa0ba902b7-01");

		assertThat(outboxOf(tenant)).singleElement().satisfies(written -> {
			assertThat(written.getEventType()).isEqualTo("HOLD_CREATED");
			assertThat(written.getCorrelationId()).isEqualTo(correlationId);
			assertThat(written.getTraceId()).isEqualTo(traceId);
			// The ids are columns of their own, not part of the payload.
			assertThat(written.getPayload()).doesNotContain(correlationId).doesNotContain(traceId);
		});
	}

	@Test
	void aRequestWithoutIdsGetsNewOnesAndTheEventKeepsThem() throws Exception {
		Tenant tenant = newTenant();

		MvcResult response = hold(tenant, null, null);

		String correlationId = response.getResponse().getHeader("X-Correlation-ID");
		String traceId = response.getResponse().getHeader("traceparent").split("-")[1];
		assertThat(outboxOf(tenant)).singleElement().satisfies(written -> {
			assertThat(written.getCorrelationId()).isEqualTo(correlationId);
			assertThat(written.getTraceId()).isEqualTo(traceId);
		});
	}

	@Test
	void anEventWrittenDuringAScheduledRunKeepsTheRunId() {
		Tenant tenant = newTenant();

		try (LogContext.Run run = LogContext.startRun("hold-sweep")) {
			write(tenant);

			assertThat(outboxOf(tenant)).singleElement().satisfies(written -> {
				assertThat(written.getCorrelationId()).isEqualTo(run.id()).startsWith("hold-sweep-");
				assertThat(written.getTraceId()).isNull();
			});
		}
	}

	@Test
	void anEventWrittenOutsideARequestOrARunHasNoIds() {
		Tenant tenant = newTenant();

		write(tenant);

		assertThat(outboxOf(tenant)).singleElement().satisfies(written -> {
			assertThat(written.getCorrelationId()).isNull();
			assertThat(written.getTraceId()).isNull();
		});
	}

	@Test
	void anOddValueInTheLoggingContextIsLeftOutAndTheEventIsStillSaved() {
		Tenant tenant = newTenant();
		MDC.put("correlationId", "bad id\nwith a new line");
		MDC.put("traceId", "NOT-A-TRACE-ID");

		write(tenant);

		assertThat(outboxOf(tenant)).singleElement().satisfies(written -> {
			assertThat(written.getCorrelationId()).isNull();
			assertThat(written.getTraceId()).isNull();
		});
	}

	@Test
	void theDatabaseRefusesAnIdThatIsNotSafe() {
		Tenant tenant = newTenant();
		OutboxEvent badCorrelation = new OutboxEvent(tenant.getId(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), "{}");
		badCorrelation.keepIds("bad id", null);
		OutboxEvent badTrace = new OutboxEvent(tenant.getId(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), "{}");
		badTrace.keepIds(null, "ABC");
		OutboxEvent tooLong = new OutboxEvent(tenant.getId(), OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), "{}");
		tooLong.keepIds("x".repeat(65), null);

		assertThatThrownBy(() -> outbox.saveAndFlush(badCorrelation)).isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> outbox.saveAndFlush(badTrace)).isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> outbox.saveAndFlush(tooLong)).isInstanceOf(DataIntegrityViolationException.class);
		assertThat(outboxOf(tenant)).isEmpty();
	}

	/** Writes one event inside a transaction, like a service does, with whatever is in the logging context now. */
	private void write(Tenant tenant) {
		new TransactionTemplate(transactionManager).executeWithoutResult(status -> writer.add(tenant.getId(),
				OutboxEventTypes.HOLD_CREATED, UUID.randomUUID(), Map.of("note", "test")));
	}

	/** A buyer holds a seat. Null ids leave the headers out. */
	private MvcResult hold(Tenant tenant, String correlationId, String traceparent) throws Exception {
		Event event = events.save(newOnSaleEvent(tenant));
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		User buyer = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
		loader.load();

		var request = post("/events/" + event.getId() + "/holds")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(buyer))
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"seat_id\": \"" + seat.getId() + "\"}");
		if (correlationId != null) {
			request.header("X-Correlation-ID", correlationId);
		}
		if (traceparent != null) {
			request.header("traceparent", traceparent);
		}
		return mockMvc.perform(request).andExpect(status().isCreated()).andReturn();
	}

	private Event newOnSaleEvent(Tenant tenant) {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return event;
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private List<OutboxEvent> outboxOf(Tenant tenant) {
		return outbox.findAll().stream().filter(written -> written.getTenantId().equals(tenant.getId())).toList();
	}
}
