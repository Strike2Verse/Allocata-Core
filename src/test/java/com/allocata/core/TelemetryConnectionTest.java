package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.security.TokenService;
import com.allocata.core.telemetry.TelemetryBus;
import com.allocata.core.telemetry.TelemetryConnections;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;

/**
 * Checks how open event streams are looked after: the heartbeat, forgetting a stream that ended, and the limit.
 * The limit is 2 here and the heartbeat is fast. Throwaway Postgres and Redis containers. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.telemetry.max-connections=2", "allocata.telemetry.heartbeat=200ms" })
@AutoConfigureMockMvc
@Testcontainers
class TelemetryConnectionTest {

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
	private TelemetryConnections connections;

	@Autowired
	private TokenService tokens;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	private final List<MvcResult> streams = new ArrayList<>();

	/** Ends the streams a test opened, so the next test starts with none. */
	@AfterEach
	void closeStreams() {
		streams.forEach(stream -> {
			if (stream.getRequest().isAsyncStarted()) {
				stream.getRequest().getAsyncContext().complete();
			}
		});
		streams.clear();
	}

	@Test
	void anOpenStreamGetsAHeartbeat() throws Exception {
		MvcResult stream = connect();

		Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(
				() -> assertThat(stream.getResponse().getContentAsString()).contains(":heartbeat"));
	}

	@Test
	void oneStreamTooManyIsRefusedAndAClosedOneFreesItsPlace() throws Exception {
		MvcResult first = connect();
		connect();
		assertThat(connections.count()).isEqualTo(2);

		open().andExpect(status().isTooManyRequests())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
				.andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

		first.getRequest().getAsyncContext().complete();
		assertThat(connections.count()).isEqualTo(1);
		connect();
		assertThat(connections.count()).isEqualTo(2);
	}

	@Test
	void aStreamThatTimesOutIsForgotten() throws Exception {
		MvcResult stream = connect();
		MockAsyncContext context = (MockAsyncContext) stream.getRequest().getAsyncContext();

		// What the server does when the connection time is over.
		for (AsyncListener listener : context.getListeners()) {
			listener.onTimeout(new AsyncEvent(context));
		}
		context.complete();

		assertThat(connections.count()).isZero();
	}

	@Test
	void aStreamThatCannotBeWrittenIsForgottenAtTheNextHeartbeat() {
		// Without the web server, so nothing tells the app that the stream ended. Only the failed send can.
		TelemetryConnections alone = new TelemetryConnections(new TelemetryBus(), 2, Duration.ofMinutes(1));
		SseEmitter emitter = alone.open(UUID.randomUUID());
		emitter.complete();

		alone.heartbeat();

		assertThat(alone.count()).isZero();
	}

	/** An admin opens the stream, and it is accepted. */
	private MvcResult connect() throws Exception {
		MvcResult stream = open().andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
		streams.add(stream);
		return stream;
	}

	/** An admin of a new tenant asks for the stream, the way a browser asks for one. */
	private ResultActions open() throws Exception {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User admin = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.ADMIN));
		return mockMvc.perform(get("/telemetry/events")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(admin))
				.accept(MediaType.TEXT_EVENT_STREAM));
	}
}
