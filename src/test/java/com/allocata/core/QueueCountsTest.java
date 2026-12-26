package com.allocata.core;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.queue.RabbitTopologyConfig;
import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Checks {@code GET /admin/queue-counts} on throwaway Postgres, Redis and RabbitMQ containers. The consumer is off,
 * so messages stay in the queue and can be counted. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters" })
@AutoConfigureMockMvc
@Testcontainers
class QueueCountsTest {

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
	private AmqpAdmin admin;

	@Autowired
	private TokenService tokens;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Test
	void theNumbersFollowTheQueues() throws Exception {
		String token = bearer(UserRole.ADMIN);
		admin.purgeQueue(RabbitTopologyConfig.QUEUE);
		admin.purgeQueue(RabbitTopologyConfig.DEAD_LETTER_QUEUE);
		expectCounts(token, 0, 0);

		rabbit.send(RabbitTopologyConfig.EXCHANGE, "fake.event", fakeMessage());
		rabbit.send(RabbitTopologyConfig.EXCHANGE, "fake.event", fakeMessage());
		// The default exchange delivers to the queue named by the routing key.
		rabbit.send("", RabbitTopologyConfig.DEAD_LETTER_QUEUE, fakeMessage());

		// RabbitMQ counts a message a moment after it was sent.
		Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> expectCounts(token, 2, 1));
	}

	@Test
	void aBuyerIsRefused() throws Exception {
		mockMvc.perform(get("/admin/queue-counts").header(HttpHeaders.AUTHORIZATION, bearer(UserRole.BUYER)))
				.andExpect(status().isForbidden());
	}

	private void expectCounts(String token, int waiting, int deadLetter) throws Exception {
		mockMvc.perform(get("/admin/queue-counts").header(HttpHeaders.AUTHORIZATION, token))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.waiting").value(waiting))
				.andExpect(jsonPath("$.data.dead_letter").value(deadLetter));
	}

	/** The header of a new user of a new tenant. */
	private String bearer(UserRole role) {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		return "Bearer " + tokens.issue(users.save(
				new User(tenant.getId(), UUID.randomUUID() + "@example.com", role)));
	}

	private static Message fakeMessage() {
		return MessageBuilder.withBody("{}".getBytes(StandardCharsets.UTF_8)).build();
	}
}
