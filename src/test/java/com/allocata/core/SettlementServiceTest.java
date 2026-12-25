package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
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
import com.allocata.core.ledger.LedgerEntry;
import com.allocata.core.ledger.LedgerEntryRepository;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.settlement.Settlement;
import com.allocata.core.settlement.SettlementRepository;
import com.allocata.core.settlement.SettlementService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Settling one day, on a real PostgreSQL: the charges of the day are added up, the fee is rounded
 * down and posted to the ledger as two rows, and the day is marked as settled. Each test has its own
 * tenant, because the ledger cannot delete rows. No test runs in a transaction of its own, because
 * the database checks each posting at COMMIT. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ SettlementService.class, LedgerService.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class SettlementServiceTest {

	/** A day that is over, whatever day the test runs on. */
	private static final LocalDate DAY = LocalDate.now(ZoneOffset.UTC).minusDays(3);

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
	private LedgerEntryRepository ledgerEntries;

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

	@Test
	void theFeeIsAPercentOfTheSumOfTheDay() {
		Shop shop = newShop();
		shop.charge(5000, at(DAY, 9));
		shop.charge(3000, at(DAY, 12));
		shop.charge(2000, at(DAY, 20));

		Settlement settlement = service.settle(shop.tenant.getId(), DAY, 5).orElseThrow();

		assertThat(settlement.getDay()).isEqualTo(DAY);
		assertThat(settlement.getChargeCount()).isEqualTo(3);
		assertThat(settlement.getGrossCents()).isEqualTo(10_000);
		assertThat(settlement.getFeePercent()).isEqualTo(5);
		assertThat(settlement.getFeeCents()).isEqualTo(500);
		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), DAY)).isPresent();
	}

	@Test
	void theFeeIsPostedAsTwoRowsThatAddUpToZero() {
		Shop shop = newShop();
		shop.charge(10_000, at(DAY, 9));

		Settlement settlement = service.settle(shop.tenant.getId(), DAY, 5).orElseThrow();

		List<LedgerEntry> rows = ledgerEntries.findByTenantIdAndTransactionId(shop.tenant.getId(),
				settlement.getLedgerTransactionId());
		assertThat(rows).hasSize(2);
		assertThat(rows.stream().mapToInt(LedgerEntry::getAmountCents).sum()).isZero();
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(500);
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-500);
		assertThat(ledger.total(shop.tenant.getId())).isZero();
	}

	@Test
	void theFeeIsRoundedDown() {
		Shop shop = newShop();
		shop.charge(999, at(DAY, 9));

		Settlement settlement = service.settle(shop.tenant.getId(), DAY, 5).orElseThrow();

		// 5% of 999 is 49.95 cents.
		assertThat(settlement.getFeeCents()).isEqualTo(49);
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isEqualTo(-49);
	}

	@Test
	void aFeeOfZeroMakesARowAndNoPosting() {
		Shop shop = newShop();
		shop.charge(10, at(DAY, 9));

		Settlement settlement = service.settle(shop.tenant.getId(), DAY, 5).orElseThrow();

		// 5% of 10 is 0.5 cents.
		assertThat(settlement.getFeeCents()).isZero();
		assertThat(settlement.getLedgerTransactionId()).isNull();
		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), DAY)).isPresent();
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isZero();
		assertThat(ledger.total(shop.tenant.getId())).isZero();
	}

	@Test
	void onlyTheChargesOfThatTenantAndDayAreCounted() {
		Shop shop = newShop();
		Shop other = newShop();
		shop.charge(1000, at(DAY, 0));
		shop.charge(2000, at(DAY.plusDays(1), 0).minusMillis(1));
		// One moment before the day and the first moment after it.
		shop.charge(4000, at(DAY, 0).minusMillis(1));
		shop.charge(8000, at(DAY.plusDays(1), 0));
		other.charge(16_000, at(DAY, 9));

		Settlement settlement = service.settle(shop.tenant.getId(), DAY, 10).orElseThrow();

		assertThat(settlement.getChargeCount()).isEqualTo(2);
		assertThat(settlement.getGrossCents()).isEqualTo(3000);
		assertThat(settlement.getFeeCents()).isEqualTo(300);
		assertThat(settlements.findByTenantIdAndDay(other.tenant.getId(), DAY)).isEmpty();
	}

	@Test
	void aDayWithoutChargesMakesNothing() {
		Shop shop = newShop();
		shop.charge(5000, at(DAY.minusDays(1), 9));

		assertThat(service.settle(shop.tenant.getId(), DAY, 5)).isEmpty();

		assertThat(settlements.findByTenantIdAndDay(shop.tenant.getId(), DAY)).isEmpty();
		assertThat(ledger.total(shop.tenant.getId())).isZero();
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isZero();
	}

	@Test
	void aDayThatIsNotOverAndABadPercentAreRefusedAndWriteNothing() {
		Shop shop = newShop();
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		shop.charge(5000, at(DAY, 9));

		assertThatThrownBy(() -> service.settle(shop.tenant.getId(), today, 5))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> service.settle(shop.tenant.getId(), today.plusDays(1), 5))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> service.settle(shop.tenant.getId(), DAY, -1))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> service.settle(shop.tenant.getId(), DAY, 101))
				.isInstanceOf(IllegalArgumentException.class);

		assertThat(settlements.findAll().stream().filter(s -> s.getTenantId().equals(shop.tenant.getId()))).isEmpty();
		assertThat(ledger.balance(shop.tenant.getId(), LedgerAccount.PLATFORM_FEE)).isZero();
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
