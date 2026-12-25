package com.allocata.core.waitlist;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Gives each waitlist entry its join time, and every time is later than the one before it.
 *
 * <p>The line is first come, first served, and it is ordered by this time. Two things could break
 * that with {@code Instant.now()}. The clock can return the same value for several calls in a row
 * (on Windows it moves about every 2 ms), so buyers who join together would tie and be ordered by
 * their random ids. And Java keeps 100 nanoseconds while PostgreSQL keeps whole microseconds, so a
 * time compared with its own stored copy could look a little earlier or later than it is. Cutting
 * the time to whole microseconds makes the Java value equal to the stored one, and moving it
 * forward by one microsecond when the clock has not moved makes each time unique in this
 * application. The time can run a few microseconds ahead of the clock for a moment, which does
 * not matter for an order.
 *
 * <p>Two application instances share no clock, so they can still produce the same microsecond.
 * Then the id decides, and the places stay consistent.
 */
final class JoinClock {

	private static final AtomicReference<Instant> LAST = new AtomicReference<>(Instant.EPOCH);

	private JoinClock() {
	}

	/** The next join time: whole microseconds, and later than any time returned before. */
	static Instant next() {
		return LAST.updateAndGet(previous -> {
			Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
			return now.isAfter(previous) ? now : previous.plus(1, ChronoUnit.MICROS);
		});
	}
}
