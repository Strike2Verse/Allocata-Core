package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.queue.OutboxEventConsumer;
import com.allocata.core.queue.RabbitTopologyConfig;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Breaks the running app and watches it recover: an admin pauses the consumer, buyers make real hold requests, the
 * events pile up in the queue, and when the admin ends the fault every one of them is handled once. Throwaway
 * Postgres, Redis and RabbitMQ containers. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.settlement.initial-delay=1h", "allocata.reconciliation.initial-delay=1h",
		"allocata.holds.sweep-delay=1h", "allocata.outbox.relay-delay=200ms", "allocata.outbox.publisher=rabbit",
		"allocata.queue.consumer-enabled=true", "allocata.chaos.check-delay=200ms" })
@AutoConfigureMockMvc
@ActiveProfiles("chaos")
@Testcontainers
class ChaosRecoveryTest {

	private static final int HOLDS = 5;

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
	private JdbcTemplate jdbc;

	@Autowired
	private AmqpAdmin admin;

	@Autowired
	private RabbitListenerEndpointRegistry listeners;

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
	void everyEventFromWhileTheConsumerWasPausedIsHandledOnceAfterwards() throws Exception {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User administrator = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.ADMIN));

		setFault(administrator, 120);
		Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> !consumerRunning());

		for (int i = 0; i < HOLDS; i++) {
			hold(tenant);
		}

		// The requests worked, and their events wait in the queue with nobody reading them.
		Awaitility.await().atMost(Duration.ofSeconds(20))
				.until(() -> waiting(RabbitTopologyConfig.QUEUE) == HOLDS);
		assertThat(handled(tenant)).isEmpty();

		setFault(administrator, 0);

		Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> handled(tenant).size() == HOLDS);
		// Each event of the outbox was handled, and none of them twice.
		assertThat(handled(tenant)).containsExactlyInAnyOrderElementsOf(written(tenant));
		assertThat(waiting(RabbitTopologyConfig.QUEUE)).isZero();
		assertThat(waiting(RabbitTopologyConfig.DEAD_LETTER_QUEUE)).isZero();
	}

	/** Switches the paused consumer fault on for the seconds, or off with 0, as an admin would. */
	private void setFault(User administrator, int seconds) throws Exception {
		mockMvc.perform(post("/chaos/fault")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(administrator))
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"fault\": \"PAUSE_CONSUMER\", \"seconds\": " + seconds + "}"))
				.andExpect(status().isOk());
	}

	private boolean consumerRunning() {
		return listeners.getListenerContainer(OutboxEventConsumer.LISTENER_ID).isRunning();
	}

	private long waiting(String queue) {
		return admin.getQueueInfo(queue).getMessageCount();
	}

	/** The ids of the events the outbox holds for the tenant. */
	private List<UUID> written(Tenant tenant) {
		return jdbc.queryForList("SELECT id FROM outbox_events WHERE tenant_id = ?", UUID.class, tenant.getId());
	}

	/** The ids of the tenant's events that the consumer has finished, one for each time it did the work. */
	private List<UUID> handled(Tenant tenant) {
		return jdbc.queryForList("SELECT p.event_id FROM processed_events p "
				+ "JOIN outbox_events o ON o.id = p.event_id WHERE o.tenant_id = ?", UUID.class, tenant.getId());
	}

	/** A new buyer holds a seat of a new event, which writes a HOLD_CREATED event to the outbox. */
	private void hold(Tenant tenant) throws Exception {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		User buyer = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
		loader.load();

		mockMvc.perform(post("/events/" + event.getId() + "/holds")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(buyer))
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"seat_id\": \"" + seat.getId() + "\"}"))
				.andExpect(status().isCreated());
	}
}
