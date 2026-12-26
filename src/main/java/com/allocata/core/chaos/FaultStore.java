package com.allocata.core.chaos;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Remembers which faults are on, and until when. Every fault has an end time, so a forgotten one stops by itself.
 * It is kept in memory: a restart ends every fault, and each instance of the app has its own.
 *
 * <p>The store exists in every run of the app, so that other parts can ask it. Only the chaos endpoint can switch a
 * fault on, and that endpoint exists only with the {@code chaos} profile.
 */
@Component
public class FaultStore {

	private static final Logger log = LoggerFactory.getLogger(FaultStore.class);

	private final Duration longest;
	private final Clock clock;

	/** The end time of each fault that was switched on. */
	private final Map<FaultType, Instant> ends = new EnumMap<>(FaultType.class);

	@Autowired
	public FaultStore(@Value("${allocata.chaos.max-duration:5m}") Duration longest) {
		this(longest, Clock.systemUTC());
	}

	/** With a clock of its own, so a test can move time instead of waiting. */
	public FaultStore(Duration longest, Clock clock) {
		if (!longest.isPositive()) {
			throw new IllegalStateException("allocata.chaos.max-duration must be more than 0");
		}
		this.longest = longest;
		this.clock = clock;
	}

	/** The longest a fault may be on. */
	public Duration longest() {
		return longest;
	}

	/**
	 * Switches a fault on for a time. Switching on one that is on already sets a new end time.
	 *
	 * @throws IllegalArgumentException if the time is not more than 0, or longer than {@link #longest()}
	 */
	public synchronized void start(FaultType fault, Duration time) {
		if (!time.isPositive() || time.compareTo(longest) > 0) {
			throw new IllegalArgumentException("A fault lasts more than 0 and at most " + longest.toSeconds()
					+ " seconds");
		}
		ends.put(fault, clock.instant().plus(time));
		log.warn("Chaos: fault {} is on for {} seconds", fault, time.toSeconds());
	}

	/** Switches a fault off. Nothing happens if it is not on. */
	public synchronized void stop(FaultType fault) {
		if (ends.remove(fault) != null) {
			log.warn("Chaos: fault {} was switched off", fault);
		}
	}

	public synchronized boolean isOn(FaultType fault) {
		return active().containsKey(fault);
	}

	/** The faults that are on now, with their end times. */
	public synchronized Map<FaultType, Instant> active() {
		Instant now = clock.instant();
		ends.values().removeIf(end -> !end.isAfter(now));
		return Map.copyOf(ends);
	}
}
