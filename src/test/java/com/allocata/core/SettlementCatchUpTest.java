package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.charge.Charge;
import com.allocata.core.charge.ChargeRepository;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.settlement.SettlementRepository;
import com.allocata.core.settlement.SettlementService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Settling every due day, on a real PostgreSQL: the days missed while the app was down are all settled,
 * today is never settled, a day without charges makes no row, and a day that fails does not stop the
 * others. The charges table is emptied before each test, so each run only sees that test's charges. Each
 * test has its own tenants, because the ledger cannot delete rows. No test runs in a transaction of its
 * own, because the database checks each posting at COMMIT. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ SettlementService.class, LedgerService.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class SettlementCatchUpTest {

	private static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);

	// Same image as docker-compose.yml, so the test matches the real database.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	/** Points the app and Flyway at the container instead of the local stack. */
	@DynamicPropertySource
	static void databaseProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
	}

	@Autowired
	private SettlementService service;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private SettlementRepository settlements;

	@Autowired
	private ChargeRepository charges;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	@Autowired
	private SeatHoldRepository holds;

	@Autowired
	private OrderRepository orders;

	@Autowired
	private JdbcTemplate jdbc;

	@BeforeEach
	void noChargesYet() {
		jdbc.update("delete from charges");
	}

	@Test
	void everyMissedDayOfEveryTenantIsSettled() {
		Shop first = newShop();
		Shop second = newShop();
		first.charge(1000, at(TODAY.minusDays(5), 12));
		first.charge(2000, at(TODAY.minusDays(3), 0));
		// The last moment of one day and the first moment of the next belong to different days.
		first.charge(4000, at(TODAY.minusDays(3), 0).minusMillis(1));
		first.charge(8000, at(TODAY.minusDays(1), 23));
		second.charge(16_000, at(TODAY.minusDays(3), 9));

		SettlementService.Run run = service.settleDueDays(10);

		assertThat(run).isEqualTo(new SettlementService.Run(5, 0));
		assertThat(settlements.findByTenantIdAndDay(first.tenant.getId(), TODAY.minusDays(5)))
				.hasValueSatisfying(s -> assertThat(s.getFeeCents()).isEqualTo(100));
		assertThat(settlements.findByTenantIdAndDay(first.tenant.getId(), TODAY.minusDays(4)))
				.hasValueSatisfying(s -> assertThat(s.getFeeCents()).isEqualTo(400));
		assertThat(settlements.findByTenantIdAndDay(first.tenant.getId(), TODAY.minusDays(3)))
				.hasValueSatisfying(s -> assertThat(s.getFeeCents()).isEqualTo(200));
		assertThat(settlements.findByTenantIdAndDay(first.tenant.getId(), TODAY.minusDays(1)))
				.hasValueSatisfying(s -> assertThat(s.getFeeCents()).isEqualTo(800));
		assertThat(settlements.findByTenantIdAndDay(second.tenant.getId(), TODAY.minusDays(3)))
				.hasValueSatisfying(s -> assertThat(s.getFeeCents()).isEqualTo(1600));
		assertThat(ledger.total(first.tenant.getId())).isZero();
		assertThat(ledger.balance(first.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-1500);
		assertThat(ledger.balance(second.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-1600);
	}

	@Test
	void todayIsNeverSettled() {
		Shop shop = newShop();
		shop.charge(1000, at(TODAY.minusDays(1), 12));
		shop.charge(5000, Instant.now());

		SettlementService.Run run = service.settleDueDays(10);

		assertThat(run).isEqualTo(new SettlementService.Run(1, 0));
		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), TODAY)).isEmpty();
		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), TODAY.minusDays(1))).isPresent();
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-100);
	}

	@Test
	void aDayWithoutChargesMakesNoRow() {
		Shop shop = newShop();
		shop.charge(1000, at(TODAY.minusDays(6), 12));
		shop.charge(1000, at(TODAY.minusDays(2), 12));

		service.settleDueDays(10);

		assertThat(settlements.findAll().stream().filter(s -> s.getTenantId().equals(shop.tenant.getId())))
				.extracting(s -> s.getDay())
				.containsExactlyInAnyOrder(TODAY.minusDays(6), TODAY.minusDays(2));
	}

	@Test
	void aDayThatFailsIsCountedAndDoesNotStopTheOthers() {
		Shop big = newShop();
		Shop small = newShop();
		// Two charges that add up to more than an int, so at 100% the fee cannot be a whole number of cents.
		big.charge(2_000_000_000, at(TODAY.minusDays(2), 9));
		big.charge(2_000_000_000, at(TODAY.minusDays(2), 10));
		small.charge(1000, at(TODAY.minusDays(2), 9));

		SettlementService.Run run = service.settleDueDays(100);

		assertThat(run).isEqualTo(new SettlementService.Run(1, 1));
		assertThat(settlements.findByTenantIdAndDay(small.tenant.getId(), TODAY.minusDays(2))).isPresent();
		assertThat(settlements.findByTenantIdAndDay(big.tenant.getId(), TODAY.minusDays(2))).isEmpty();
		assertThat(ledger.total(big.tenant.getId())).isZero();
		assertThat(ledger.balance(big.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isZero();
	}

	@Test
	void aBadPercentSettlesNothing() {
		Shop shop = newShop();
		shop.charge(1000, at(TODAY.minusDays(2), 9));

		assertThatThrownBy(() -> service.settleDueDays(101)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> service.settleDueDays(-1)).isInstanceOf(IllegalArgumentException.class);

		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), TODAY.minusDays(2))).isEmpty();
	}

	/** A moment of a day in UTC, on the hour. */
	private static Instant at(LocalDate day, int hour) {
		return day.atStartOfDay(ZoneOffset.UTC).plusHours(hour).toInstant();
	}

	/** A tenant with one buyer and one event, where charges can be made at any moment. */
	private Shop newShop() {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User buyer = users.save(new User(tenant.getId(), UUID.randomUUID() + "@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return new Shop(tenant, buyer, events.save(event));
	}

	private final class Shop {
		final Tenant tenant;
		final User buyer;
		final Event event;
		int seatNumber;

		Shop(Tenant tenant, User buyer, Event event) {
			this.tenant = tenant;
			this.buyer = buyer;
			this.event = event;
		}

		/** A charge of the given amount, saved as made at the given moment, with an order of its own. */
		void charge(int amountCents, Instant madeAt) {
			Seat seat = new Seat(tenant.getId(), event.getId(), "S" + seatNumber++, amountCents);
			seat.hold();
			seats.save(seat);
			SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
					Instant.now().plus(5, ChronoUnit.MINUTES)));
			Order order = orders.save(new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), amountCents));
			// The ledger id is only a label here: these tests are about the sum, not about the payment.
			Charge charge = new Charge(tenant.getId(), buyer.getId(), order.getId(), amountCents, UUID.randomUUID(),
					"key-" + UUID.randomUUID());
			ReflectionTestUtils.setField(charge, "createdAt", madeAt);
			charges.save(charge);
		}
	}
}
