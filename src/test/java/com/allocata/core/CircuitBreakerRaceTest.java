package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.allocata.core.breaker.BreakerState;
import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitOpenException;

/**
 * Many threads use one breaker at the same moment. Only one of them may be the canary, and the
 * counts must stay right. The canary is held inside its call with a latch, so every other thread
 * is sure to arrive while it is still running.
 */
class CircuitBreakerRaceTest {

	private static final int WINDOW = 20;
	private static final int THREADS = 32;
	private static final Duration COOLDOWN = Duration.ofSeconds(30);

	private final MovableClock clock = new MovableClock();
	private final ExecutorService pool = Executors.newFixedThreadPool(THREADS);

	@AfterEach
	void stopThreads() {
		pool.shutdownNow();
	}

	@Test
	void ofManyThreadsAfterTheCooldownOnlyOneIsTheCanary() throws Exception {
		CircuitBreaker breaker = openBreaker();
		clock.advance(COOLDOWN);
		AtomicInteger realCalls = new AtomicInteger();
		AtomicInteger refused = new AtomicInteger();
		CountDownLatch releaseCanary = new CountDownLatch(1);

		List<Future<?>> threads = startTogether(THREADS, () -> {
			try {
				breaker.call(() -> {
					realCalls.incrementAndGet();
					waitFor(releaseCanary);
					return "sent";
				});
			}
			catch (CircuitOpenException e) {
				refused.incrementAndGet();
			}
		});

		// Everyone but the canary has been turned away while the canary is still running.
		Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> refused.get() == THREADS - 1);
		assertThat(realCalls).hasValue(1);
		assertThat(breaker.state()).isEqualTo(BreakerState.HALF_OPEN);

		releaseCanary.countDown();
		finish(threads);

		assertThat(realCalls).hasValue(1);
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
	}

	@Test
	void aFailingCanaryUnderTheSameRaceOpensTheBreakerAgain() throws Exception {
		CircuitBreaker breaker = openBreaker();
		clock.advance(COOLDOWN);
		AtomicInteger realCalls = new AtomicInteger();
		AtomicInteger refused = new AtomicInteger();
		AtomicInteger failedCanaries = new AtomicInteger();
		CountDownLatch releaseCanary = new CountDownLatch(1);

		List<Future<?>> threads = startTogether(THREADS, () -> {
			try {
				breaker.call(() -> {
					realCalls.incrementAndGet();
					waitFor(releaseCanary);
					throw new IllegalStateException("still down");
				});
			}
			catch (CircuitOpenException e) {
				refused.incrementAndGet();
			}
			catch (IllegalStateException e) {
				failedCanaries.incrementAndGet();
			}
		});

		Awaitility.await().atMost(10, TimeUnit.SECONDS).until(() -> refused.get() == THREADS - 1);
		releaseCanary.countDown();
		finish(threads);

		assertThat(realCalls).hasValue(1);
		assertThat(failedCanaries).hasValue(1);
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
		// The cooldown started over when the canary failed, so the next call is refused.
		assertThatThrownBy(() -> breaker.call(() -> "sent")).isInstanceOf(CircuitOpenException.class);
	}

	@Test
	void manyThreadsSucceedingTogetherAreCountedWithoutLosingAny() throws Exception {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW, COOLDOWN, clock);
		AtomicInteger realCalls = new AtomicInteger();

		finish(startTogether(THREADS, () -> {
			for (int i = 0; i < 50; i++) {
				breaker.call(realCalls::incrementAndGet);
			}
		}));

		assertThat(realCalls).hasValue(THREADS * 50);
		assertThat(breaker.state()).isEqualTo(BreakerState.CLOSED);
		assertThat(breaker.recentCalls()).isEqualTo(WINDOW);
		assertThat(breaker.recentFailures()).isZero();
	}

	@Test
	void manyThreadsFailingTogetherOpenTheBreakerOnce() throws Exception {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW, COOLDOWN, clock);

		finish(startTogether(THREADS, () -> {
			try {
				breaker.call(() -> {
					throw new IllegalStateException("the provider is down");
				});
			}
			catch (IllegalStateException | CircuitOpenException e) {
				// Either it failed, or the breaker had already opened and turned it away.
			}
		}));

		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
		// Every call fails, so it opens exactly when 20 are recorded. Calls that were already running
		// at that moment are not counted, and later calls are refused.
		assertThat(breaker.recentFailures()).isEqualTo(WINDOW);
	}

	private CircuitBreaker openBreaker() {
		CircuitBreaker breaker = new CircuitBreaker("fake-provider", WINDOW, COOLDOWN, clock);
		for (int i = 0; i < WINDOW; i++) {
			assertThatThrownBy(() -> breaker.call(() -> {
				throw new IllegalStateException("the provider is down");
			})).isInstanceOf(IllegalStateException.class);
		}
		assertThat(breaker.state()).isEqualTo(BreakerState.OPEN);
		return breaker;
	}

	/** Starts the task on {@code count} threads and lets them all go at the same moment. */
	private List<Future<?>> startTogether(int count, Runnable task) throws InterruptedException {
		CountDownLatch go = new CountDownLatch(1);
		List<Future<?>> futures = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			futures.add(pool.submit(() -> {
				waitFor(go);
				task.run();
			}));
		}
		go.countDown();
		return futures;
	}

	/** Waits for every thread and shows any error a thread had. */
	private static void finish(List<Future<?>> threads) throws Exception {
		for (Future<?> thread : threads) {
			thread.get(30, TimeUnit.SECONDS);
		}
	}

	private static void waitFor(CountDownLatch latch) {
		try {
			if (!latch.await(30, TimeUnit.SECONDS)) {
				throw new IllegalStateException("The latch was never opened");
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
