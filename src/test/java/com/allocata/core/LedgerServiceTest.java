package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerEntry;
import com.allocata.core.ledger.LedgerEntryRepository;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * Posting a payment to the ledger, on a real PostgreSQL. A post writes a debit and a credit that
 * add up to zero, and a bad amount or two equal accounts write nothing. No test runs in a
 * transaction of its own, because the database checks the balance at COMMIT and the service must
 * commit for that check to run. The ledger cannot delete rows, so each test uses its own tenant.
 * All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(LedgerService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LedgerServiceTest {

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
	void aPostWritesTwoRowsWithTheSameTransactionIdAndOppositeSigns() {
		Tenant tenant = newTenant();

		UUID transactionId = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);

		List<LedgerEntry> rows = entries.findByTransactionId(transactionId);
		assertThat(rows).hasSize(2);
		assertThat(rows).allSatisfy(row -> assertThat(row.getTenantId()).isEqualTo(tenant.getId()));
		// The debit is positive and the credit is negative, and together they add up to zero.
		assertThat(rows).extracting(LedgerEntry::getAccount, LedgerEntry::getAmountCents)
				.containsExactlyInAnyOrder(tuple("CASH", 5000), tuple("TICKET_REVENUE", -5000));
		assertThat(rows.stream().mapToInt(LedgerEntry::getAmountCents).sum()).isZero();
	}

	@Test
	void twoPostsAreTwoSeparateTransactions() {
		Tenant tenant = newTenant();

		UUID first = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		UUID second = ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 3000);

		assertThat(first).isNotEqualTo(second);
		assertThat(entries.findByTransactionId(first)).hasSize(2);
		assertThat(entries.findByTransactionId(second)).hasSize(2);
	}

	@Test
	void anAmountOfZeroOrLessIsRefusedAndNothingIsWritten() {
		Tenant tenant = newTenant();

		assertThatThrownBy(() -> ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 0))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, -100))
				.isInstanceOf(IllegalArgumentException.class);

		assertThat(rowsOf(tenant)).isZero();
	}

	@Test
	void twoEqualAccountsAreRefusedAndNothingIsWritten() {
		Tenant tenant = newTenant();

		assertThatThrownBy(() -> ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.CASH, 5000))
				.isInstanceOf(IllegalArgumentException.class);

		assertThat(rowsOf(tenant)).isZero();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "ledger-post-" + UUID.randomUUID()));
	}

	private int rowsOf(Tenant tenant) {
		return jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE tenant_id = ?", Integer.class,
				tenant.getId());
	}
}
