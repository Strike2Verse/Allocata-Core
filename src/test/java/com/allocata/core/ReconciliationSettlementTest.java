package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Statement;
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
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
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
import com.allocata.core.reconciliation.Mismatch;
import com.allocata.core.reconciliation.ReconciliationCheck;
import com.allocata.core.reconciliation.ReconciliationReport;
import com.allocata.core.reconciliation.ReconciliationService;
import com.allocata.core.settlement.Settlement;
import com.allocata.core.settlement.SettlementService;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Checking settlements and orders against the ledger, on a real PostgreSQL. A tenant with settled days and
 * paid orders has no difference. Then the data is tampered with in several ways, and each one must be found
 * with the right numbers. The ledger cannot be edited, so the test switches the database triggers off for its
 * own connection (the test user may do that) to play someone who edits the database by hand. Each test has
 * its own tenant, because the ledger cannot delete rows. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ ReconciliationService.class, SettlementService.class, LedgerService.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class ReconciliationSettlementTest {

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
	private ReconciliationService reconciliation;

	@Autowired
	private SettlementService settlementService;

	@Autowired
	private LedgerService ledger;

	@Autowired
	private PlatformTransactionManager transactionManager;

	@Autowired
	private JdbcTemplate jdbc;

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
	void settledDaysAndPaidOrdersThatAgreeHaveNoDifference() {
		Shop shop = newShop();
		shop.pay(10_000, at(TODAY.minusDays(3), 12));
		shop.pay(5000, at(TODAY.minusDays(2), 12));
		// A fee of 0 makes a settlement without a ledger transaction.
		shop.pay(5, at(TODAY.minusDays(1), 12));
		shop.pay(7000, Instant.now());
		shop.settle(TODAY.minusDays(3));
		shop.settle(TODAY.minusDays(2));
		Settlement zeroFee = shop.settle(TODAY.minusDays(1));

		assertThat(zeroFee.getFeeCents()).isZero();
		assertThat(reconciliation.check(shop.tenant.getId()).mismatches()).isEmpty();
	}

	@Test
	void aChangedFeeInASettlementIsFound() {
		Shop shop = newShop();
		shop.pay(10_000, at(TODAY.minusDays(2), 12));
		Settlement settlement = shop.settle(TODAY.minusDays(2));
		jdbc.update("update settlements set fee_cents = 1010 where id = ?", settlement.getId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		// The settlement now says 1010, and the ledger holds the 1000 that was posted.
		assertThat(found).containsExactlyInAnyOrder(
				new Mismatch(ReconciliationCheck.TICKET_REVENUE_BALANCE, null, -8990, -9000),
				new Mismatch(ReconciliationCheck.PLATFORM_FEE_BALANCE, null, -1010, -1000),
				new Mismatch(ReconciliationCheck.SETTLEMENT_REVENUE_ROW, settlement.getId(), 1010, 1000),
				new Mismatch(ReconciliationCheck.SETTLEMENT_FEE_ROW, settlement.getId(), -1010, -1000));
	}

	@Test
	void aDeletedSettlementIsFound() {
		Shop shop = newShop();
		shop.pay(10_000, at(TODAY.minusDays(2), 12));
		Settlement settlement = shop.settle(TODAY.minusDays(2));
		jdbc.update("delete from settlements where id = ?", settlement.getId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		// The ledger still holds a fee that no settlement explains.
		assertThat(found).containsExactlyInAnyOrder(
				new Mismatch(ReconciliationCheck.TICKET_REVENUE_BALANCE, null, -10_000, -9000),
				new Mismatch(ReconciliationCheck.PLATFORM_FEE_BALANCE, null, 0, -1000));
	}

	@Test
	void aSettlementWithExtraLedgerRowsIsFound() {
		Shop shop = newShop();
		shop.pay(10_000, at(TODAY.minusDays(2), 12));
		Settlement settlement = shop.settle(TODAY.minusDays(2));
		// Two more rows that add up to 0 in the same transaction, so only the number of rows is wrong.
		byHand("insert into ledger_entries (tenant_id, transaction_id, account, amount_cents) values ('"
				+ shop.tenant.getId() + "', '" + settlement.getLedgerTransactionId() + "', 'CASH', 5), ('"
				+ shop.tenant.getId() + "', '" + settlement.getLedgerTransactionId() + "', 'CASH', -5)");

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactly(
				new Mismatch(ReconciliationCheck.SETTLEMENT_ROW_COUNT, settlement.getId(), 2, 4));
	}

	@Test
	void aSettlementWhoseStoredSumIsNotTheSumOfItsDayIsFound() {
		Shop shop = newShop();
		shop.pay(10_000, at(TODAY.minusDays(2), 12));
		Settlement settlement = shop.settle(TODAY.minusDays(2));
		jdbc.update("update settlements set gross_cents = 9000 where id = ?", settlement.getId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactly(
				new Mismatch(ReconciliationCheck.SETTLEMENT_GROSS, settlement.getId(), 10_000, 9000));
	}

	@Test
	void aChargeThatAppearsOnAnAlreadySettledDayIsFound() {
		Shop shop = newShop();
		shop.pay(10_000, at(TODAY.minusDays(2), 12));
		Settlement settlement = shop.settle(TODAY.minusDays(2));
		// A late charge, otherwise correct, on a day that was settled without it.
		shop.pay(500, at(TODAY.minusDays(2), 20));

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactly(
				new Mismatch(ReconciliationCheck.SETTLEMENT_GROSS, settlement.getId(), 10_500, 10_000));
	}

	@Test
	void aPaidOrderWithoutAChargeIsFound() {
		Shop shop = newShop();
		shop.pay(5000, at(TODAY.minusDays(2), 12));
		Order paidButNotCharged = shop.newOrder(3000, true);

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactly(
				new Mismatch(ReconciliationCheck.ORDER_CHARGE_COUNT, paidButNotCharged.getId(), 1, 0));
	}

	@Test
	void aChargeOfAnOrderThatIsNotPaidIsFound() {
		Shop shop = newShop();
		Charge charge = shop.pay(5000, at(TODAY.minusDays(2), 12));
		jdbc.update("update orders set status = 'CANCELLED' where id = ?", charge.getOrderId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactly(new Mismatch(ReconciliationCheck.CHARGE_ORDER_NOT_PAID, charge.getId(), 1, 0));
	}

	@Test
	void aPaidOrderWhoseChargeIsNotItsPriceIsFound() {
		Shop shop = newShop();
		Charge charge = shop.pay(5000, at(TODAY.minusDays(2), 12));
		jdbc.update("update orders set price_cents = 6000 where id = ?", charge.getOrderId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactly(new Mismatch(ReconciliationCheck.ORDER_CHARGE_AMOUNT, charge.getOrderId(), 6000, 5000));
	}

	/** Runs one statement with the database triggers off, like someone who edits the database by hand. */
	private void byHand(String sql) {
		jdbc.execute((ConnectionCallback<Void>) connection -> {
			try (Statement statement = connection.createStatement()) {
				statement.execute("set session_replication_role = replica");
				try {
					statement.executeUpdate(sql);
				}
				finally {
					statement.execute("set session_replication_role = origin");
				}
			}
			return null;
		});
	}

	/** A moment of a day in UTC, on the hour. */
	private static Instant at(LocalDate day, int hour) {
		return day.atStartOfDay(ZoneOffset.UTC).plusHours(hour).toInstant();
	}

	/** A tenant with one buyer and one event, where payments can be made. */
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

		/** A 10 percent settlement of one day. */
		Settlement settle(LocalDate day) {
			return settlementService.settle(tenant.getId(), day, 10).orElseThrow();
		}

		/** A pending order, or a PAID one, for a seat of its own. */
		Order newOrder(int priceCents, boolean paid) {
			return new TransactionTemplate(transactionManager).execute(status -> {
				Seat seat = new Seat(tenant.getId(), event.getId(), "S" + seatNumber++, priceCents);
				seat.hold();
				seats.save(seat);
				SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
						Instant.now().plus(5, ChronoUnit.MINUTES)));
				Order order = new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), priceCents);
				if (paid) {
					order.pay();
				}
				return orders.save(order);
			});
		}

		/**
		 * A payment as the app makes it: the order, the ledger posting and the charge are saved in one
		 * transaction, and the charge is saved as made at the given moment.
		 */
		Charge pay(int amountCents, Instant madeAt) {
			return new TransactionTemplate(transactionManager).execute(status -> {
				Seat seat = new Seat(tenant.getId(), event.getId(), "S" + seatNumber++, amountCents);
				seat.hold();
				seats.save(seat);
				SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
						Instant.now().plus(5, ChronoUnit.MINUTES)));
				Order order = new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), amountCents);
				order.pay();
				orders.save(order);
				UUID transactionId = amountCents > 0
						? ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, amountCents)
						: null;
				Charge charge = new Charge(tenant.getId(), buyer.getId(), order.getId(), amountCents, transactionId,
						"key-" + UUID.randomUUID());
				ReflectionTestUtils.setField(charge, "createdAt", madeAt);
				return charges.save(charge);
			});
		}
	}
}
