package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerEntry;
import com.allocata.core.ledger.LedgerEntryRepository;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * Reversals, on a real PostgreSQL: a reversal flips every row and brings the balance back, the
 * original rows stay as they were, and a transaction can be reversed only once, even when two
 * requests arrive together. The database refuses a second reversal on its own as well. No test runs
 * in a transaction of its own, because the database checks each posting at COMMIT. The ledger
 * cannot delete rows, so each test uses its own tenant. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(LedgerService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LedgerReversalTest {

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
	private LedgerService ledger;

	@Autowired
	private LedgerEntryRepository entries;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void aReversalFlipsEveryRowAndTheBalanceGoesBack() {
		Tenant tenant = newTenant();
		UUID first = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 3000);

		UUID reversal = ledger.reverse(tenant.getId(), first);

		assertThat(reversal).isNotEqualTo(first);
		List<LedgerEntry> rows = entries.findByTenantIdAndTransactionId(tenant.getId(), reversal);
		assertThat(rows).extracting(LedgerEntry::getAccount, LedgerEntry::getAmountCents)
				.containsExactlyInAnyOrder(tuple("CASH", -5000), tuple("TICKET_REVENUE", 5000));
		// Every row of the reversal names the transaction it undoes.
		assertThat(rows).allSatisfy(row -> assertThat(row.getReversesTransactionId()).isEqualTo(first));
		// The 5000 payment is undone. Only the 3000 payment is left.
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isEqualTo(3000);
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(-3000);
		assertThat(ledger.total(tenant.getId())).isZero();
	}

	@Test
	void theOriginalRowsAreLeftAsTheyWere() {
		Tenant tenant = newTenant();
		UUID original = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);

		ledger.reverse(tenant.getId(), original);

		List<LedgerEntry> rows = entries.findByTenantIdAndTransactionId(tenant.getId(), original);
		assertThat(rows).extracting(LedgerEntry::getAccount, LedgerEntry::getAmountCents)
				.containsExactlyInAnyOrder(tuple("CASH", 5000), tuple("TICKET_REVENUE", -5000));
		assertThat(rows).allSatisfy(row -> assertThat(row.getReversesTransactionId()).isNull());
	}

	@Test
	void aSecondReversalIsRefused() {
		Tenant tenant = newTenant();
		UUID original = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		ledger.reverse(tenant.getId(), original);

		assertThatThrownBy(() -> ledger.reverse(tenant.getId(), original))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));

		// Still undone once, not twice.
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isZero();
		assertThat(rowsOf(tenant)).isEqualTo(4);
	}

	@Test
	void aReversalCannotBeReversed() {
		Tenant tenant = newTenant();
		UUID original = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		UUID reversal = ledger.reverse(tenant.getId(), original);

		assertThatThrownBy(() -> ledger.reverse(tenant.getId(), reversal))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));

		assertThat(rowsOf(tenant)).isEqualTo(4);
	}

	@Test
	void twoReversalsAtTheSameMomentLetOnlyOneThrough() throws Exception {
		Tenant tenant = newTenant();
		UUID original = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			CountDownLatch go = new CountDownLatch(1);
			List<Future<UUID>> attempts = new ArrayList<>();
			for (int i = 0; i < 2; i++) {
				attempts.add(pool.submit(() -> {
					go.await();
					return ledger.reverse(tenant.getId(), original);
				}));
			}
			go.countDown();

			int reversed = 0;
			int refused = 0;
			for (Future<UUID> attempt : attempts) {
				try {
					attempt.get(30, TimeUnit.SECONDS);
					reversed++;
				}
				catch (ExecutionException e) {
					assertThat(e.getCause()).isInstanceOfSatisfying(ApiException.class,
							refusal -> assertThat(refusal.code()).isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));
					refused++;
				}
			}

			assertThat(reversed).isEqualTo(1);
			assertThat(refused).isEqualTo(1);
		}
		finally {
			pool.shutdownNow();
		}
		// One payment and one reversal: four rows, and the money is back to zero.
		assertThat(rowsOf(tenant)).isEqualTo(4);
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isZero();
	}

	@Test
	void anUnknownTransactionAndAnotherTenantsTransactionAreNotFound() {
		Tenant mine = newTenant();
		Tenant other = newTenant();
		UUID theirs = ledger.post(other.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);

		assertThatThrownBy(() -> ledger.reverse(mine.getId(), UUID.randomUUID()))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
		assertThatThrownBy(() -> ledger.reverse(mine.getId(), theirs))
				.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));

		// The other tenant's payment was not touched.
		assertThat(ledger.balance(other.getId(), LedgerAccount.CASH)).isEqualTo(5000);
		assertThat(rowsOf(other)).isEqualTo(2);
	}

	@Test
	void theDatabaseItselfRefusesASecondReversalOfTheSameTransaction() {
		Tenant tenant = newTenant();
		UUID original = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		ledger.reverse(tenant.getId(), original);

		// A row written by hand, around the service, that undoes the same transaction on the same account.
		assertThatThrownBy(() -> jdbc.update("""
				INSERT INTO ledger_entries (tenant_id, transaction_id, account, amount_cents, reverses_transaction_id)
				VALUES (?, ?, 'CASH', -5000, ?)
				""", tenant.getId(), UUID.randomUUID(), original)).isInstanceOf(DataIntegrityViolationException.class);

		assertThat(rowsOf(tenant)).isEqualTo(4);
	}

	@Test
	void aRowCannotUndoItsOwnTransaction() {
		Tenant tenant = newTenant();
		UUID transactionId = UUID.randomUUID();

		assertThatThrownBy(() -> jdbc.update("""
				INSERT INTO ledger_entries (tenant_id, transaction_id, account, amount_cents, reverses_transaction_id)
				VALUES (?, ?, 'CASH', 5000, ?)
				""", tenant.getId(), transactionId, transactionId)).isInstanceOf(DataIntegrityViolationException.class);

		assertThat(rowsOf(tenant)).isZero();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "ledger-reverse-" + UUID.randomUUID()));
	}

	private int rowsOf(Tenant tenant) {
		return jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE tenant_id = ?", Integer.class,
				tenant.getId());
	}
}
