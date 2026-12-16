package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.hold.FreeSeatKeys;
import com.allocata.core.hold.HoldKeys;
import com.allocata.core.hold.SeatClaimResult;
import com.allocata.core.hold.SeatClaimer;

/**
 * Checks that {@link SeatClaimer} and {@code claim_seat.lua} return the right outcomes and
 * allow only one winner under concurrent claims on a real Redis container. All ids are fake.
 */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@Testcontainers
class SeatClaimerTest {

	// Same images as docker-compose.yml, so Redis and Postgres match the local stack.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	/** Points the app and Flyway at the throwaway containers instead of the local stack. */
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
	private SeatClaimer claimer;

	@Autowired
	private StringRedisTemplate redis;

	@BeforeEach
	void emptyRedis() {
		redis.execute((RedisCallback<Void>) connection -> {
			connection.serverCommands().flushAll();
			return null;
		});
	}

	@Test
	void claimedSeatLeavesFreeSetAndAddsBuyer() {
		UUID tenantId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		UUID seatId = UUID.randomUUID();
		UUID buyerId = UUID.randomUUID();
		seedFreeSeats(tenantId, eventId, seatId);

		SeatClaimResult result = claimer.claim(tenantId, eventId, seatId, buyerId);

		assertThat(result).isEqualTo(SeatClaimResult.CLAIMED);
		assertThat(freeSeats(tenantId, eventId)).isEmpty();
		assertThat(holders(tenantId, eventId)).containsExactly(buyerId.toString());
	}

	@Test
	void secondBuyerOnSameSeatGetsSeatNotFree() {
		UUID tenantId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		UUID seatId = UUID.randomUUID();
		UUID firstBuyer = UUID.randomUUID();
		UUID secondBuyer = UUID.randomUUID();
		seedFreeSeats(tenantId, eventId, seatId);
		assertThat(claimer.claim(tenantId, eventId, seatId, firstBuyer)).isEqualTo(SeatClaimResult.CLAIMED);

		SeatClaimResult result = claimer.claim(tenantId, eventId, seatId, secondBuyer);

		assertThat(result).isEqualTo(SeatClaimResult.SEAT_NOT_FREE);
		assertThat(holders(tenantId, eventId)).containsExactly(firstBuyer.toString());
	}

	@Test
	void sameBuyerOnSecondSeatGetsAlreadyHoldingWithoutChangingFreeSet() {
		UUID tenantId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		UUID firstSeat = UUID.randomUUID();
		UUID secondSeat = UUID.randomUUID();
		UUID buyerId = UUID.randomUUID();
		seedFreeSeats(tenantId, eventId, firstSeat, secondSeat);
		assertThat(claimer.claim(tenantId, eventId, firstSeat, buyerId)).isEqualTo(SeatClaimResult.CLAIMED);

		SeatClaimResult result = claimer.claim(tenantId, eventId, secondSeat, buyerId);

		assertThat(result).isEqualTo(SeatClaimResult.ALREADY_HOLDING);
		assertThat(freeSeats(tenantId, eventId)).containsExactly(secondSeat.toString());
		assertThat(holders(tenantId, eventId)).containsExactly(buyerId.toString());
	}

	@Test
	void unknownSeatGetsSeatNotFree() {
		UUID tenantId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		UUID realSeat = UUID.randomUUID();
		UUID unknownSeat = UUID.randomUUID();
		UUID buyerId = UUID.randomUUID();
		seedFreeSeats(tenantId, eventId, realSeat);

		SeatClaimResult result = claimer.claim(tenantId, eventId, unknownSeat, buyerId);

		assertThat(result).isEqualTo(SeatClaimResult.SEAT_NOT_FREE);
		assertThat(freeSeats(tenantId, eventId)).containsExactly(realSeat.toString());
		assertThat(holders(tenantId, eventId)).isEmpty();
	}

	@Test
	void fiftyBuyersRacingForOneSeatGiveExactlyOneClaimed() throws Exception {
		UUID tenantId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		UUID seatId = UUID.randomUUID();
		seedFreeSeats(tenantId, eventId, seatId);

		int buyers = 50;
		CountDownLatch ready = new CountDownLatch(buyers);
		CountDownLatch go = new CountDownLatch(1);
		List<Future<SeatClaimResult>> futures = new ArrayList<>(buyers);

		try (ExecutorService pool = Executors.newFixedThreadPool(buyers)) {
			for (int i = 0; i < buyers; i++) {
				UUID buyerId = UUID.randomUUID();
				futures.add(pool.submit(() -> {
					ready.countDown();
					assertThat(go.await(10, TimeUnit.SECONDS)).isTrue();
					return claimer.claim(tenantId, eventId, seatId, buyerId);
				}));
			}

			// Release all 50 threads at the same instant so they contend on the same seat.
			assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			go.countDown();

			List<SeatClaimResult> results = new ArrayList<>(buyers);
			for (Future<SeatClaimResult> future : futures) {
				results.add(future.get(10, TimeUnit.SECONDS));
			}

			long claimed = results.stream().filter(r -> r == SeatClaimResult.CLAIMED).count();
			long notFree = results.stream().filter(r -> r == SeatClaimResult.SEAT_NOT_FREE).count();
			assertThat(claimed).isEqualTo(1);
			assertThat(notFree).isEqualTo(buyers - 1);
			assertThat(freeSeats(tenantId, eventId)).isEmpty();
			assertThat(holders(tenantId, eventId)).hasSize(1);
		}
	}

	@Test
	void releasedSeatCanBeClaimedAgain() {
		UUID tenantId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		UUID seatId = UUID.randomUUID();
		UUID buyerId = UUID.randomUUID();
		seedFreeSeats(tenantId, eventId, seatId);
		assertThat(claimer.claim(tenantId, eventId, seatId, buyerId)).isEqualTo(SeatClaimResult.CLAIMED);

		boolean released = claimer.release(tenantId, eventId, seatId, buyerId);

		assertThat(released).isTrue();
		assertThat(freeSeats(tenantId, eventId)).containsExactly(seatId.toString());
		assertThat(holders(tenantId, eventId)).isEmpty();
		assertThat(claimer.claim(tenantId, eventId, seatId, buyerId)).isEqualTo(SeatClaimResult.CLAIMED);
	}

	@Test
	void releaseByBuyerWithoutClaimChangesNothing() {
		UUID tenantId = UUID.randomUUID();
		UUID eventId = UUID.randomUUID();
		UUID seatId = UUID.randomUUID();
		UUID holder = UUID.randomUUID();
		UUID otherBuyer = UUID.randomUUID();
		seedFreeSeats(tenantId, eventId, seatId);
		assertThat(claimer.claim(tenantId, eventId, seatId, holder)).isEqualTo(SeatClaimResult.CLAIMED);

		boolean released = claimer.release(tenantId, eventId, seatId, otherBuyer);

		assertThat(released).isFalse();
		assertThat(freeSeats(tenantId, eventId)).isEmpty();
		assertThat(holders(tenantId, eventId)).containsExactly(holder.toString());
	}

	// Helpers

	private void seedFreeSeats(UUID tenantId, UUID eventId, UUID... seatIds) {
		String[] ids = new String[seatIds.length];
		for (int i = 0; i < seatIds.length; i++) {
			ids[i] = seatIds[i].toString();
		}
		redis.opsForSet().add(FreeSeatKeys.forEvent(tenantId, eventId), ids);
	}

	private Set<String> freeSeats(UUID tenantId, UUID eventId) {
		return redis.opsForSet().members(FreeSeatKeys.forEvent(tenantId, eventId));
	}

	private Set<String> holders(UUID tenantId, UUID eventId) {
		return redis.opsForSet().members(HoldKeys.forEvent(tenantId, eventId));
	}
}
