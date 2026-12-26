package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.UnsupportedEncodingException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * The whole path of the live stream, with nothing done by hand: a buyer holds a seat, the hold writes its event to
 * the outbox, the relay job sends it to RabbitMQ, the stream's own queue gets a copy, and it appears on the open
 * stream of the tenant's admin. The consumer is on too, as in a running app. Throwaway Postgres, Redis and RabbitMQ
 * containers. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.settlement.initial-delay=1h", "allocata.reconciliation.initial-delay=1h",
		"allocata.holds.sweep-delay=1h", "allocata.outbox.relay-delay=200ms", "allocata.outbox.publisher=rabbit",
		"allocata.queue.consumer-enabled=true", "allocata.telemetry.listener-enabled=true" })
@AutoConfigureMockMvc
@Testcontainers
class TelemetryStreamTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	@Container
	static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4-alpine")
			.withExposedPorts(5672)
			.waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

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
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
		registry.add("spring.rabbitmq.username", () -> "guest");
		registry.add("spring.rabbitmq.password", () -> "guest");
	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	@Autowired
	private FreeSeatLoader loader;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Test
	void aHoldRequestShowsUpOnTheStreamOfItsTenantsAdminAndNoOther() throws Exception {
		Tenant tenant = newTenant();
		MvcResult mine = connect(tenant);
		MvcResult other = connect(newTenant());
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		User buyer = newUser(tenant, UserRole.BUYER);
		loader.load();

		MvcResult hold = mockMvc.perform(post("/events/" + event.getId() + "/holds")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(buyer))
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"seat_id\": \"" + seat.getId() + "\"}"))
				.andExpect(status().isCreated())
				.andReturn();

		Awaitility.await().atMost(Duration.ofSeconds(20))
				.untilAsserted(() -> assertThat(body(mine)).contains("event:HOLD_CREATED"));
		String correlationId = hold.getResponse().getHeader("X-Correlation-ID");
		assertThat(body(mine)).contains("\"correlation_id\":\"" + correlationId + "\"");
		// Nothing about who bought what is on the stream.
		assertThat(body(mine)).doesNotContain(buyer.getId().toString(), "@example.com", seat.getId().toString());
		assertThat(body(other)).doesNotContain("HOLD_CREATED", correlationId);

		mine.getRequest().getAsyncContext().complete();
		other.getRequest().getAsyncContext().complete();
	}

	/** An admin of the tenant opens the stream. */
	private MvcResult connect(Tenant tenant) throws Exception {
		String token = tokens.issue(newUser(tenant, UserRole.ADMIN));
		return mockMvc.perform(get("/telemetry/events").header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
				.andExpect(status().isOk())
				.andExpect(request().asyncStarted())
				.andReturn();
	}

	private static String body(MvcResult stream) throws UnsupportedEncodingException {
		return stream.getResponse().getContentAsString();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
	}

	private User newUser(Tenant tenant, UserRole role) {
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", role));
	}
}
