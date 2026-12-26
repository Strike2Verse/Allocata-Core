package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.security.TokenService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The console log is JSON, on throwaway Postgres and Redis containers. The console output is read from the start
 * of the app. A small test-only endpoint writes one log line while a request is
 * handled, so the ids of that request can be looked for. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters" })
@AutoConfigureMockMvc
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class StructuredLogTest {

	private static final String REQUEST_LINE = "A line written while a request is handled";

	/** The start of a line in the old plain format: a time, then a level, then the id brackets. */
	private static final Pattern PLAIN_LOG_LINE = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\S+\\s+\\w+ \\[.*\\] \\d+ ---");

	private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+\\.[A-Za-z]{2,}");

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

	/** Writes one log line while a request is handled, like any real endpoint would. */
	@TestConfiguration
	static class LogEndpointConfig {

		@Bean
		LogEndpoint logEndpoint() {
			return new LogEndpoint();
		}
	}

	@RestController
	static class LogEndpoint {

		@GetMapping("/test-logs/line")
		String line() {
			LoggerFactory.getLogger("test.request").info(REQUEST_LINE);
			return "ok";
		}
	}

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenService tokens;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	private final JsonMapper json = JsonMapper.builder().build();

	@Test
	void everyLogLineIsJsonWithATimeALevelAndAMessage(CapturedOutput output) {
		List<JsonNode> logLines = jsonLines(output);

		assertThat(logLines).isNotEmpty();
		for (JsonNode node : logLines) {
			assertThat(node.hasNonNull("@timestamp")).as(node.toString()).isTrue();
			assertThat(node.hasNonNull("level")).as(node.toString()).isTrue();
			assertThat(node.hasNonNull("message")).as(node.toString()).isTrue();
		}
		// No line is in the old plain format. Other output that is not from logging, such as the warning that
		// Mockito prints on its own, is not looked at.
		assertThat(lines(output)).noneMatch(line -> PLAIN_LOG_LINE.matcher(line).find());
	}

	@Test
	void theIdsOfARequestAreFieldsOfItsLogLines(CapturedOutput output) throws Exception {
		String correlationId = "log-test-" + UUID.randomUUID();

		mockMvc.perform(get("/test-logs/line")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(newBuyer()))
				.header("X-Correlation-ID", correlationId))
				.andExpect(status().isOk());

		JsonNode line = jsonLines(output).stream()
				.filter(node -> REQUEST_LINE.equals(node.path("message").asString()))
				.findFirst().orElseThrow(() -> new AssertionError("The request line was not logged"));
		assertThat(line.path("correlationId").asString()).isEqualTo(correlationId);
		assertThat(line.path("traceId").asString()).isNotBlank();
	}

	@Test
	void aLineOutsideARequestHasNoIds(CapturedOutput output) {
		// Startup lines are written before any request, so they have no ids, and the fields are missing.
		JsonNode startup = jsonLines(output).stream()
				.filter(node -> node.path("message").asString().startsWith("Started "))
				.findFirst().orElseThrow(() -> new AssertionError("The startup line was not logged"));
		assertThat(startup.has("correlationId")).isFalse();
		assertThat(startup.has("traceId")).isFalse();
	}

	@Test
	void noLineHasAnEmailAddress(CapturedOutput output) throws Exception {
		mockMvc.perform(get("/test-logs/line")
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + tokens.issue(newBuyer())))
				.andExpect(status().isOk());

		assertThat(lines(output)).noneMatch(line -> EMAIL.matcher(line).find());
	}

	private User newBuyer() {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		return users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
	}

	/**
	 * The console lines of this test's own app, from its "Starting" line on. An app of an earlier test class can
	 * still be writing before that, for example a job that cannot reach its stopped database, so those lines are
	 * left out. The log format is set once for the whole test run, by the first app that starts, and every app
	 * test uses the default JSON format of application.yml.
	 */
	private static List<String> lines(CapturedOutput output) {
		List<String> all = output.getAll().lines().filter(line -> !line.isBlank()).toList();
		int start = 0;
		for (int i = 0; i < all.size(); i++) {
			if (all.get(i).contains("Starting StructuredLogTest")) {
				start = i;
				break;
			}
		}
		return all.subList(start, all.size());
	}

	/** The lines that are JSON objects, read. A line that starts with a brace but is not valid JSON fails the test. */
	private List<JsonNode> jsonLines(CapturedOutput output) {
		return lines(output).stream().filter(line -> line.startsWith("{")).map(this::parse).toList();
	}

	private JsonNode parse(String line) {
		try {
			return json.readTree(line);
		}
		catch (RuntimeException e) {
			throw new AssertionError("Not a JSON line: " + line, e);
		}
	}
}
