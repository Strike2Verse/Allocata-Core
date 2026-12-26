package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * Follows one request across the queue: a real hold request writes an event, the relay sends it to
 * RabbitMQ, and the consumer logs it with the ids of that request. Also checks that unsafe ids in a
 * message are ignored and that no id stays behind for the next message. Throwaway Postgres, Redis
 * and RabbitMQ containers. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.settlement.initial-delay=1h", "allocata.reconciliation.initial-delay=1h",
		"allocata.holds.sweep-delay=1h", "allocata.outbox.relay-delay=200ms", "allocata.outbox.publisher=rabbit",
		"allocata.queue.consumer-enabled=true" })
@AutoConfigureMockMvc
@Testcontainers
class CorrelationAcrossQueueTest {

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
	private RabbitTemplate rabbit;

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

	private final List<ILoggingEvent> logged = new CopyOnWriteArrayList<>();

	private final AppenderBase<ILoggingEvent> capture = new AppenderBase<>() {
		@Override
		protected void append(ILoggingEvent line) {
			// Read the logging context now, on the thread that logs, not later on the test thread.
			line.getMDCPropertyMap();
			logged.add(line);
		}
	};

	private Logger consumerLogger;

	@BeforeEach
	void startCapturing() {
		consumerLogger = (Logger) LoggerFactory.getLogger(OutboxEventConsumer.class);
		capture.start();
		consumerLogger.addAppender(capture);
	}

	@AfterEach
	void stopCapturing() {
		consumerLogger.detachAppender(capture);
	}

	@Test
	void theConsumerLogsWithTheIdsOfTheRequestThatCausedTheEvent() throws Exception {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));

		MvcResult response = hold(tenant);

		String correlationId = response.getResponse().getHeader("X-Correlation-ID");
		String traceId = response.getResponse().getHeader("traceparent").split("-")[1];
		Map<String, String> ids = idsOfTheLineWith("tenant=" + tenant.getId());
		assertThat(ids).containsEntry("correlationId", correlationId).containsEntry("traceId", traceId);
	}

	@Test
	void unsafeIdsInAMessageAreIgnored() {
		String eventId = UUID.randomUUID().toString();

		send(eventId, "bad id\nwith a new line", "NOT-A-TRACE-ID");

		assertThat(idsOfTheLineWith(eventId)).doesNotContainKeys("correlationId", "traceId");
	}

	@Test
	void theIdsOfOneMessageDoNotStayForTheNext() {
		String first = UUID.randomUUID().toString();
		String second = UUID.randomUUID().toString();

		send(first, "fake-first-1", "0123456789abcdef0123456789abcdef");
		send(second, null, null);

		assertThat(idsOfTheLineWith(first)).containsEntry("correlationId", "fake-first-1");
		// The same consumer thread handles both, one after the other.
		assertThat(idsOfTheLineWith(second)).doesNotContainKeys("correlationId", "traceId");
	}

	/** Puts a message on the queue by hand, as someone outside the app could. Null ids leave the headers out. */
	private void send(String eventId, String correlationId, String traceId) {
		var message = MessageBuilder.withBody("{}".getBytes(StandardCharsets.UTF_8))
				.setHeader("event-type", "FAKE_EVENT")
				.setHeader("event-id", eventId);
		if (correlationId != null) {
			message.setHeader("correlation-id", correlationId);
		}
		if (traceId != null) {
			message.setHeader("trace-id", traceId);
		}
		Message built = message.build();
		rabbit.send(RabbitTopologyConfig.EXCHANGE, "fake.event", built);
	}

	/** Waits for the consumer's line that contains the text, and returns the ids it was logged with. */
	private Map<String, String> idsOfTheLineWith(String text) {
		Awaitility.await().atMost(Duration.ofSeconds(20))
				.until(() -> logged.stream().anyMatch(line -> line.getFormattedMessage().contains(text)));
		return logged.stream().filter(line -> line.getFormattedMessage().contains(text)).findFirst().orElseThrow()
				.getMDCPropertyMap();
	}

	/** A new buyer holds a seat of a new event, which writes a HOLD_CREATED event to the outbox. */
	private MvcResult hold(Tenant tenant) throws Exception {
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		User buyer = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
		loader.load();

		return mockMvc.perform(post("/events/" + event.getId() + "/holds")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(buyer))
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"seat_id\": \"" + seat.getId() + "\"}"))
				.andExpect(status().isCreated())
				.andReturn();
	}
}
