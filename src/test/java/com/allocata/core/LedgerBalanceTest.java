package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * Balances are worked out by adding up entries, on a real PostgreSQL. They are never stored, so
 * they always match the rows. No test runs in a transaction of its own, because the database
 * checks each posting at COMMIT. The ledger cannot delete rows, so each test uses its own tenant.
 * All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(LedgerService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LedgerBalanceTest {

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
	private TenantRepository tenants;

	@Test
	void aTenantWithNoEntriesHasZeroBalances() {
		Tenant tenant = newTenant();

		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isZero();
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.TICKET_REVENUE)).isZero();
		assertThat(ledger.total(tenant.getId())).isZero();
	}

	@Test
	void aBalanceIsTheSumOfThePostings() {
		Tenant tenant = newTenant();

		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 3000);

		// Cash is a debit balance, so it is positive. Revenue is a credit balance, so it is negative.
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isEqualTo(8000);
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(-8000);
	}

	@Test
	void aPostingTheOtherWayTakesMoneyBack() {
		Tenant tenant = newTenant();
		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);

		// A part refund of 2000 is a normal posting in the opposite direction.
		ledger.post(tenant.getId(), LedgerAccount.TICKET_REVENUE, LedgerAccount.CASH, 2000);

		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isEqualTo(3000);
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(-3000);
	}

	@Test
	void allAccountsOfATenantAddUpToZero() {
		Tenant tenant = newTenant();

		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 1234);
		ledger.post(tenant.getId(), LedgerAccount.TICKET_REVENUE, LedgerAccount.CASH, 700);

		assertThat(ledger.total(tenant.getId())).isZero();
		long both = ledger.balance(tenant.getId(), LedgerAccount.CASH)
				+ ledger.balance(tenant.getId(), LedgerAccount.TICKET_REVENUE);
		assertThat(both).isZero();
	}

	@Test
	void anotherTenantsEntriesAreNotCounted() {
		Tenant mine = newTenant();
		Tenant other = newTenant();

		ledger.post(mine.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 5000);
		ledger.post(other.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, 9000);

		assertThat(ledger.balance(mine.getId(), LedgerAccount.CASH)).isEqualTo(5000);
		assertThat(ledger.balance(other.getId(), LedgerAccount.CASH)).isEqualTo(9000);
	}

	@Test
	void aBalanceLargerThanAnIntDoesNotOverflow() {
		Tenant tenant = newTenant();

		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, Integer.MAX_VALUE);
		ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, Integer.MAX_VALUE);

		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isEqualTo(2L * Integer.MAX_VALUE);
		assertThat(ledger.total(tenant.getId())).isZero();
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "ledger-balance-" + UUID.randomUUID()));
	}
}
