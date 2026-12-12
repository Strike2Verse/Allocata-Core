package com.allocata.core.seed;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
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
 * Loads fake demo data when the app starts with the "demo" profile, and never otherwise.
 * Running it again does nothing, because it skips a tenant whose slug already exists.
 * All values are made up; emails use the reserved example.com domain, and every demo user
 * has the same fake password, {@link #DEMO_PASSWORD}, stored only as a BCrypt hash.
 */
@Component
@Profile("demo")
@Order(1) // before the seats are copied to Redis
public class DemoSeedRunner implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(DemoSeedRunner.class);

	/** The shared fake password of every demo user. It only exists when the demo profile is on. */
	public static final String DEMO_PASSWORD = "demo-password";

	static final String[] ROWS = { "A", "B" };
	static final int SEATS_PER_ROW = 5;
	static final int BUYERS_PER_TENANT = 3;

	private final TenantRepository tenants;
	private final UserRepository users;
	private final EventRepository events;
	private final SeatRepository seats;
	private final PasswordEncoder passwordEncoder;

	public DemoSeedRunner(TenantRepository tenants, UserRepository users, EventRepository events,
			SeatRepository seats, PasswordEncoder passwordEncoder) {
		this.tenants = tenants;
		this.users = users;
		this.events = events;
		this.seats = seats;
		this.passwordEncoder = passwordEncoder;
	}

	@Override
	@Transactional
	public void run(ApplicationArguments args) {
		seedTenant("Demo Arena", "demo-arena", "arena", "Demo Arena Hall",
				"Demo Rock Night", "Demo Jazz Evening");
		seedTenant("Demo Theatre", "demo-theatre", "theatre", "Demo Theatre Stage",
				"Demo Play", "Demo Comedy Show");
	}

	private void seedTenant(String name, String slug, String emailPrefix, String venue, String draftEventName,
			String onSaleEventName) {
		if (tenants.findBySlug(slug).isPresent()) {
			log.info("Demo seed: tenant {} already exists, skipping", slug);
			return;
		}

		Tenant tenant = tenants.save(new Tenant(name, slug));

		users.save(new User(tenant.getId(), emailPrefix + "-admin@example.com", UserRole.ADMIN,
				passwordEncoder.encode(DEMO_PASSWORD)));
		for (int i = 1; i <= BUYERS_PER_TENANT; i++) {
			users.save(new User(tenant.getId(), emailPrefix + "-buyer" + i + "@example.com", UserRole.BUYER,
					passwordEncoder.encode(DEMO_PASSWORD)));
		}

		// Buyers cannot see drafts, so each tenant also gets one event that is on sale.
		seedSeats(events.save(newEvent(tenant, draftEventName, venue, 30)));
		Event onSale = newEvent(tenant, onSaleEventName, venue, 45);
		onSale.putOnSale();
		seedSeats(events.save(onSale));

		log.info("Demo seed: created tenant {} with 1 admin, {} buyers, 2 events and {} seats per event",
				slug, BUYERS_PER_TENANT, ROWS.length * SEATS_PER_ROW);
	}

	private static Event newEvent(Tenant tenant, String name, String venue, int daysFromNow) {
		return new Event(tenant.getId(), name, venue,
				Instant.now().plus(daysFromNow, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS));
	}

	private void seedSeats(Event event) {
		// Row A costs more than row B. Prices are whole cents.
		for (String row : ROWS) {
			int priceCents = row.equals("A") ? 5000 : 3000;
			for (int number = 1; number <= SEATS_PER_ROW; number++) {
				seats.save(new Seat(event.getTenantId(), event.getId(), row + number, priceCents));
			}
		}
	}
}
