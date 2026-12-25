package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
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
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

/**
 * Checking the charges of a tenant against its ledger, on a real PostgreSQL. A clean tenant has no
 * difference. Then the data is tampered with in several ways, and each one must be found with the right
 * numbers. The ledger cannot be edited, so the test switches the database triggers off for its own
 * connection (the test user may do that) to play someone who edits the database by hand. Each test has
 * its own tenant, because the ledger cannot delete rows. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ ReconciliationService.class, LedgerService.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class ReconciliationServiceTest {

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
	void aTenantWithoutAnythingAndACleanTenantHaveNoDifference() {
		assertThat(reconciliation.check(newShop().tenant.getId()).ok()).isTrue();

		Shop shop = newShop();
		shop.pay(5000);
		shop.pay(3000);
		shop.pay(0);

		ReconciliationReport report = reconciliation.check(shop.tenant.getId());

		assertThat(report.mismatches()).isEmpty();
		assertThat(report.ok()).isTrue();
		assertThat(report.tenantId()).isEqualTo(shop.tenant.getId());
	}

	@Test
	void aChargeWithAChangedAmountIsFound() {
		Shop shop = newShop();
		Charge first = shop.pay(5000);
		shop.pay(3000);
		jdbc.update("update charges set amount_cents = 5100 where id = ?", first.getId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		// The charges now add up to 8100, and the ledger holds 8000. The order still says 5000.
		assertThat(found).containsExactlyInAnyOrder(
				new Mismatch(ReconciliationCheck.CASH_BALANCE, null, 8100, 8000),
				new Mismatch(ReconciliationCheck.TICKET_REVENUE_BALANCE, null, -8100, -8000),
				new Mismatch(ReconciliationCheck.CHARGE_CASH_ROW, first.getId(), 5100, 5000),
				new Mismatch(ReconciliationCheck.CHARGE_REVENUE_ROW, first.getId(), -5100, -5000),
				new Mismatch(ReconciliationCheck.ORDER_CHARGE_AMOUNT, first.getOrderId(), 5000, 5100));
	}

	@Test
	void aDeletedChargeIsFound() {
		Shop shop = newShop();
		Charge first = shop.pay(5000);
		shop.pay(3000);
		jdbc.update("delete from charges where id = ?", first.getId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		// The ledger still holds the 5000 that no charge explains, and a PAID order has no charge.
		assertThat(found).containsExactlyInAnyOrder(
				new Mismatch(ReconciliationCheck.CASH_BALANCE, null, 3000, 8000),
				new Mismatch(ReconciliationCheck.TICKET_REVENUE_BALANCE, null, -3000, -8000),
				new Mismatch(ReconciliationCheck.ORDER_CHARGE_COUNT, first.getOrderId(), 1, 0));
	}

	@Test
	void anEditedLedgerRowIsFound() {
		Shop shop = newShop();
		Charge first = shop.pay(5000);
		shop.pay(3000);
		byHand("update ledger_entries set amount_cents = 5100 where tenant_id = '" + shop.tenant.getId()
				+ "' and transaction_id = '" + first.getLedgerTransactionId() + "' and account = 'CASH'");

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		// The ledger no longer adds up to 0, cash is 100 too high, and the charge's cash row is 100 too high.
		assertThat(found).containsExactlyInAnyOrder(
				new Mismatch(ReconciliationCheck.LEDGER_TOTAL, null, 0, 100),
				new Mismatch(ReconciliationCheck.CASH_BALANCE, null, 8000, 8100),
				new Mismatch(ReconciliationCheck.CHARGE_CASH_ROW, first.getId(), 5000, 5100));
	}

	@Test
	void aChargeWhoseLedgerTransactionHasExtraRowsIsFound() {
		Shop shop = newShop();
		Charge first = shop.pay(5000);
		// Two more rows that add up to 0 in the same transaction, so only the number of rows is wrong.
		byHand("insert into ledger_entries (tenant_id, transaction_id, account, amount_cents) values ('"
				+ shop.tenant.getId() + "', '" + first.getLedgerTransactionId() + "', 'PLATFORM_FEE', 10), ('"
				+ shop.tenant.getId() + "', '" + first.getLedgerTransactionId() + "', 'PLATFORM_FEE', -10)");

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactly(new Mismatch(ReconciliationCheck.CHARGE_ROW_COUNT, first.getId(), 2, 4));
	}

	@Test
	void aChargeWithoutItsLedgerTransactionIsFound() {
		Shop shop = newShop();
		Charge first = shop.pay(5000);
		jdbc.update("update charges set ledger_transaction_id = ? where id = ?", UUID.randomUUID(), first.getId());

		List<Mismatch> found = reconciliation.check(shop.tenant.getId()).mismatches();

		assertThat(found).containsExactlyInAnyOrder(
				new Mismatch(ReconciliationCheck.CHARGE_CASH_ROW, first.getId(), 5000, 0),
				new Mismatch(ReconciliationCheck.CHARGE_REVENUE_ROW, first.getId(), -5000, 0),
				new Mismatch(ReconciliationCheck.CHARGE_ROW_COUNT, first.getId(), 2, 0));
	}

	@Test
	void theProblemsOfAnotherTenantAreNotReported() {
		Shop clean = newShop();
		Shop broken = newShop();
		clean.pay(5000);
		broken.pay(5000);
		jdbc.update("delete from charges where tenant_id = ?", broken.tenant.getId());

		assertThat(reconciliation.check(clean.tenant.getId()).ok()).isTrue();
		assertThat(reconciliation.check(broken.tenant.getId()).ok()).isFalse();
	}

	@Test
	void aPaymentThatCommitsDuringTheCheckIsNeverReportedAsADifference() throws Exception {
		Shop shop = newShop();
		AtomicBoolean writing = new AtomicBoolean(true);
		Thread writer = new Thread(() -> {
			try {
				for (int i = 0; i < 100; i++) {
					shop.pay(1000 + i);
				}
			}
			finally {
				writing.set(false);
			}
		});
		List<Mismatch> seen = new ArrayList<>();
		int checks = 0;

		writer.start();
		while (writing.get()) {
			seen.addAll(reconciliation.check(shop.tenant.getId()).mismatches());
			checks++;
		}
		writer.join();
		seen.addAll(reconciliation.check(shop.tenant.getId()).mismatches());

		assertThat(checks).isPositive();
		assertThat(seen).isEmpty();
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

		/**
		 * A payment as the app makes it: the order, the ledger posting and the charge are saved in one
		 * transaction. A free payment has no posting.
		 */
		Charge pay(int amountCents) {
			return new TransactionTemplate(transactionManager).execute(status -> {
				Seat seat = new Seat(tenant.getId(), event.getId(), "S" + seatNumber++, amountCents);
				seat.hold();
				seats.save(seat);
				SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), buyer.getId(),
						Instant.now().plus(5, ChronoUnit.MINUTES)));
				Order order = new Order(tenant.getId(), buyer.getId(), seat.getId(), hold.getId(), amountCents);
				// A payment makes the order PAID, and the reconciliation also checks that.
				order.pay();
				orders.save(order);
				UUID transactionId = amountCents > 0
						? ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, amountCents)
						: null;
				return charges.save(new Charge(tenant.getId(), buyer.getId(), order.getId(), amountCents,
						transactionId, "key-" + UUID.randomUUID()));
			});
		}
	}
}
