package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.allocata.core.waitlist.WaitlistEntry;

/**
 * The join time of a waitlist entry decides the order of the line, so it must never tie and must
 * equal what the database stores. No database or Spring is needed. All data here is fake.
 */
class WaitlistJoinTimeTest {

	private static final UUID TENANT = UUID.randomUUID();
	private static final UUID EVENT = UUID.randomUUID();

	@Test
	void eachEntryJoinsStrictlyLaterThanTheOneBeforeEvenWhenTheClockStandsStill() {
		List<Instant> times = new ArrayList<>();
		// Thousands of entries in a loop are made far faster than the clock moves, which is the case that tied.
		for (int i = 0; i < 5000; i++) {
			times.add(newEntry().getCreatedAt());
		}

		for (int i = 1; i < times.size(); i++) {
			assertThat(times.get(i)).isAfter(times.get(i - 1));
		}
	}

	@Test
	void aJoinTimeHasWholeMicrosecondsSoItEqualsTheStoredCopy() {
		for (int i = 0; i < 1000; i++) {
			// PostgreSQL keeps microseconds, so any finer digits would not survive a round trip.
			assertThat(newEntry().getCreatedAt().getNano() % 1000).isZero();
		}
	}

	@Test
	void aJoinTimeStaysCloseToTheRealClock() {
		Instant before = Instant.now();

		Instant joined = newEntry().getCreatedAt();

		assertThat(joined).isBetween(before.minus(Duration.ofSeconds(1)), Instant.now().plus(Duration.ofSeconds(1)));
	}

	@Test
	void manyThreadsJoiningTogetherNeverGetTheSameTime() throws Exception {
		int threads = 8;
		int perThread = 2000;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch go = new CountDownLatch(1);
			List<Future<List<Instant>>> futures = new ArrayList<>();
			for (int t = 0; t < threads; t++) {
				Callable<List<Instant>> task = () -> {
					go.await();
					List<Instant> times = new ArrayList<>();
					for (int i = 0; i < perThread; i++) {
						times.add(newEntry().getCreatedAt());
					}
					return times;
				};
				futures.add(pool.submit(task));
			}
			go.countDown();

			Set<Instant> all = new HashSet<>();
			for (Future<List<Instant>> future : futures) {
				List<Instant> times = future.get(30, TimeUnit.SECONDS);
				// Within one thread the times only go up.
				for (int i = 1; i < times.size(); i++) {
					assertThat(times.get(i)).isAfter(times.get(i - 1));
				}
				all.addAll(times);
			}
			assertThat(all).hasSize(threads * perThread);
		}
		finally {
			pool.shutdownNow();
		}
	}

	private static WaitlistEntry newEntry() {
		return new WaitlistEntry(TENANT, EVENT, UUID.randomUUID());
	}
}
