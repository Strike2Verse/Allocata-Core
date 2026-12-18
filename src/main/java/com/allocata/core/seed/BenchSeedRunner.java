package com.allocata.core.seed;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Loads the data for the speed test (Phase 20) when the app starts with the "bench" profile,
 * and never otherwise: one tenant with 1 admin, 1000 buyers and one event on sale with 5 seats.
 * Running it again does nothing, because it skips a tenant whose slug already exists.
 * All values are made up; emails use the reserved example.com domain. Every user has the same
 * fake password, {@link #BENCH_PASSWORD}. It is hashed once and the hash is shared, because
 * hashing 1000 times would make the start slow and the hash is not what the test measures.
 */
@Component
@Profile("bench")
public class BenchSeedRunner implements SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(BenchSeedRunner.class);

	/** The shared fake password of every bench user. It only exists when the bench profile is on. */
	public static final String BENCH_PASSWORD = "bench-password";

	static final String SLUG = "bench-arena";
	static final String EVENT_NAME = "Bench Burst Night";
	static final int BUYERS = 1000;
	static final int SEATS = 5;

	private final TenantRepository tenants;
	private final UserRepository users;
	private final EventRepository events;
	private final SeatRepository seats;
	private final PasswordEncoder passwordEncoder;

	public BenchSeedRunner(TenantRepository tenants, UserRepository users, EventRepository events,
			SeatRepository seats, PasswordEncoder passwordEncoder) {
		this.tenants = tenants;
		this.users = users;
		this.events = events;
		this.seats = seats;
		this.passwordEncoder = passwordEncoder;
	}

	/** Runs once all beans exist, so before the seats are copied to Redis and before any request. */
	@Override
	@Transactional
	public void afterSingletonsInstantiated() {
		if (tenants.findBySlug(SLUG).isPresent()) {
			log.info("Bench seed: tenant {} already exists, skipping", SLUG);
			return;
		}

		Tenant tenant = tenants.save(new Tenant("Bench Arena", SLUG));
		String hash = passwordEncoder.encode(BENCH_PASSWORD);

		List<User> newUsers = new ArrayList<>();
		newUsers.add(new User(tenant.getId(), "bench-admin@example.com", UserRole.ADMIN, hash));
		for (int i = 1; i <= BUYERS; i++) {
			newUsers.add(new User(tenant.getId(), "bench-buyer" + i + "@example.com", UserRole.BUYER, hash));
		}
		users.saveAll(newUsers);

		Event event = new Event(tenant.getId(), EVENT_NAME, "Bench Arena Hall",
				Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS));
		event.putOnSale();
		event = events.save(event);

		for (int number = 1; number <= SEATS; number++) {
			seats.save(new Seat(tenant.getId(), event.getId(), "A" + number, 5000));
		}

		log.info("Bench seed: created tenant {} with 1 admin, {} buyers and 1 event on sale with {} seats",
				SLUG, BUYERS, SEATS);
	}
}
