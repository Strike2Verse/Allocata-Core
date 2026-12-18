package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.ratelimit.RateLimitDecision;
import com.allocata.core.ratelimit.RateLimitProperties;
import com.allocata.core.ratelimit.RateLimiter;

/**
 * The sliding window counter and its Redis script, on a real Redis container. Every test uses its
 * own key, so tests cannot affect each other. All keys are fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@Testcontainers
class RateLimiterTest {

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

	private static final Duration MINUTE = Duration.ofMinutes(1);

	@Autowired
	private RateLimiter limiter;

	@Test
	void theFirstHundredPassAndTheHundredAndFirstIsRefused() {
		String key = newKey();

		for (int i = 1; i <= 100; i++) {
			assertThat(limiter.check(key, 100, MINUTE).allowed()).as("request " + i).isTrue();
		}

		RateLimitDecision refused = limiter.check(key, 100, MINUTE);
		assertThat(refused.allowed()).isFalse();
		assertThat(refused.retryAfter()).isPositive().isLessThanOrEqualTo(MINUTE);
	}

	@Test
	void theWindowSlidesSoWaitingLetsTheCallerIn() throws Exception {
		String key = newKey();
		Duration window = Duration.ofSeconds(1);
		for (int i = 0; i < 3; i++) {
			assertThat(limiter.check(key, 3, window).allowed()).isTrue();
		}
		RateLimitDecision refused = limiter.check(key, 3, window);
		assertThat(refused.allowed()).isFalse();

		// A refused request was not counted, so waiting as long as it was told is enough.
		Thread.sleep(refused.retryAfter().toMillis() + 100);

		assertThat(limiter.check(key, 3, window).allowed()).isTrue();
	}

	@Test
	void everyKeyHasItsOwnCount() {
		String busy = newKey();
		String quiet = newKey();
		for (int i = 0; i < 5; i++) {
			limiter.check(busy, 5, MINUTE);
		}

		assertThat(limiter.check(busy, 5, MINUTE).allowed()).isFalse();
		assertThat(limiter.check(quiet, 5, MINUTE).allowed()).isTrue();
	}

	@Test
	void manyRequestsAtTheSameMomentNeverPassTheLimit() throws Exception {
		String key = newKey();
		int callers = 300;
		CountDownLatch ready = new CountDownLatch(callers);
		CountDownLatch go = new CountDownLatch(1);
		List<Future<Boolean>> results = new ArrayList<>(callers);

		try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
			for (int i = 0; i < callers; i++) {
				results.add(pool.submit(() -> {
					ready.countDown();
					assertThat(go.await(30, TimeUnit.SECONDS)).isTrue();
					return limiter.check(key, 100, MINUTE).allowed();
				}));
			}
			assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
			go.countDown();
			int allowed = 0;
			for (Future<Boolean> result : results) {
				if (result.get(60, TimeUnit.SECONDS)) {
					allowed++;
				}
			}
			assertThat(allowed).isEqualTo(100);
		}
	}

	@Test
	void theSettingsStartWithTheAgreedLimits() {
		// The tests run with a high limit, so the defaults are read from a new object.
		RateLimitProperties defaults = new RateLimitProperties();

		assertThat(defaults.getRequests()).isEqualTo(100);
		assertThat(defaults.getLoginRequests()).isEqualTo(10);
		assertThat(defaults.getWindow()).isEqualTo(MINUTE);
	}

	// Helpers

	private static String newKey() {
		return "allocata:test:ratelimit:" + UUID.randomUUID();
	}
}
