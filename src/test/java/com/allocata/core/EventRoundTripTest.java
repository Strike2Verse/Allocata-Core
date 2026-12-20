package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxStatus;
import com.allocata.core.queue.OutboxEventConsumer;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * The whole trip of an event on throwaway Postgres, Redis and RabbitMQ containers: a buyer holds a
 * seat, the hold writes its event in the same transaction, the relay job sends it to RabbitMQ, and
 * the consumer receives it with the same ids. Nobody calls the relay or the consumer by hand. All
 * data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		// The hold sweep stays out of the way. The relay runs often and sends to RabbitMQ, and the
		// consumer is on, which the test settings turn off for the other tests.
		"allocata.holds.sweep-delay=1h", "allocata.outbox.relay-delay=200ms", "allocata.outbox.publisher=rabbit",
		"allocata.queue.consumer-enabled=true" })
@Testcontainers
class EventRoundTripTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	@Container
	static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4-alpine")
			.withExposedPorts(5672)
			.waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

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
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
		registry.add("spring.rabbitmq.username", () -> "guest");
		registry.add("spring.rabbitmq.password", () -> "guest");
	}

	@Autowired
	private HoldService holdService;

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

	@Autowired
	private OutboxEventRepository outbox;

	private final ListAppender<ILoggingEvent> consumed = new ListAppender<>();
	private Logger consumerLog;

	@BeforeEach
	void startCapturing() {
		consumerLog = (Logger) LoggerFactory.getLogger(OutboxEventConsumer.class);
		consumed.start();
		consumerLog.addAppender(consumed);
	}

	@AfterEach
	void stopCapturing() {
		consumerLog.detachAppender(consumed);
	}

	@Test
	void aHoldEventTravelsFromTheDatabaseThroughRabbitMqToTheConsumer() {
		Tenant tenant = tenants.save(new Tenant("Fake Arena", "trip-" + UUID.randomUUID()));
		User buyer = users.save(new User(tenant.getId(), "trip-buyer@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();

		SeatHold hold = holdService.hold(new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER), event.getId(),
				seat.getId());

		// The hold saved its event in the same transaction, as PENDING.
		OutboxEvent written = outbox.findAll().stream()
				.filter(e -> e.getTenantId().equals(tenant.getId())).findFirst().orElseThrow();
		assertThat(written.getEventType()).isEqualTo("HOLD_CREATED");
		assertThat(written.getAggregateId()).isEqualTo(hold.getId());

		// Then the relay sends it, and the consumer receives it. Nobody calls either by hand.
		Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(lines())
				.anySatisfy(line -> assertThat(line).contains("Received event HOLD_CREATED",
						"id=" + written.getId(), "tenant=" + tenant.getId())));
		Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(
				outbox.findById(written.getId()).orElseThrow().getStatus()).isEqualTo(OutboxStatus.SENT));
	}

	private List<String> lines() {
		return List.copyOf(consumed.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
	}
}
