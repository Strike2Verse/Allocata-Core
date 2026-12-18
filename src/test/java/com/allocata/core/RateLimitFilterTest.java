package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The rate limit on real requests, with small limits, on throwaway Postgres and Redis containers.
 * The callers use addresses from the blocks reserved for examples, so no real address is involved.
 * Every test uses its own address, so tests cannot count against each other.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		"allocata.rate-limit.requests=5", "allocata.rate-limit.login-requests=3" })
@AutoConfigureMockMvc
@Testcontainers
class RateLimitFilterTest {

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

	@Test
	void theSixthRequestFromOneAddressIsRefused() throws Exception {
		String address = "203.0.113.10";
		for (int i = 1; i <= 5; i++) {
			// There is no token, so the answer is 401, which still counts as a request.
			from(address, get("/events")).andExpect(status().isUnauthorized());
		}

		String retryAfter = from(address, get("/events"))
				.andExpect(status().isTooManyRequests())
				.andExpect(jsonPath("$.success").value(false))
				.andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
				.andExpect(jsonPath("$.trace_id").isNotEmpty())
				.andExpect(header().exists("X-Correlation-ID"))
				.andReturn().getResponse().getHeader("Retry-After");

		assertThat(Integer.parseInt(retryAfter)).isBetween(1, 60);
	}

	@Test
	void everyAddressHasItsOwnLimit() throws Exception {
		String busy = "203.0.113.20";
		for (int i = 0; i < 6; i++) {
			from(busy, get("/events"));
		}

		from(busy, get("/events")).andExpect(status().isTooManyRequests());
		from("198.51.100.20", get("/events")).andExpect(status().isUnauthorized());
	}

	@Test
	void theHealthCheckIsNeverCountedOrRefused() throws Exception {
		String address = "203.0.113.30";
		for (int i = 0; i < 10; i++) {
			// The answer may be UP or DOWN, depending on the services around the test. It is never 429.
			int answer = from(address, get("/actuator/health")).andReturn().getResponse().getStatus();
			assertThat(answer).isNotEqualTo(429);
		}

		// Nothing was counted, so the caller still has the whole limit.
		from(address, get("/events")).andExpect(status().isUnauthorized());
	}

	@Test
	void loginHasALowerLimitOfItsOwn() throws Exception {
		String address = "203.0.113.40";
		for (int i = 1; i <= 3; i++) {
			from(address, post("/auth/login").contentType(MediaType.APPLICATION_JSON)
					.content("{\"email\": \"nobody@example.com\", \"password\": \"wrong-password\"}"))
					.andExpect(status().isUnauthorized());
		}

		from(address, post("/auth/login").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\": \"nobody@example.com\", \"password\": \"wrong-password\"}"))
				.andExpect(status().isTooManyRequests())
				.andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));

		// Other requests of the same address still have some of the general limit left.
		from(address, get("/events")).andExpect(status().isUnauthorized());
	}

	// Helpers

	/** Sends a request that looks as if it came from this address. */
	private ResultActions from(String address, MockHttpServletRequestBuilder request)
			throws Exception {
		RequestPostProcessor fromAddress = servletRequest -> {
			servletRequest.setRemoteAddr(address);
			return servletRequest;
		};
		return mockMvc.perform(request.with(fromAddress));
	}
}
