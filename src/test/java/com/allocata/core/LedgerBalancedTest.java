package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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

import com.allocata.core.api.ApiException;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * The ledger stays balanced when many threads use it at the same moment, on a real PostgreSQL:
 * every transaction adds up to zero and has exactly two rows, every tenant adds up to zero, and the
 * balances are what the postings add up to. The ledger cannot delete rows, so each test uses its
 * own tenants. No test runs in a transaction of its own, because the database checks each posting
 * at COMMIT. All data here is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(LedgerService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LedgerBalancedTest {

	private static final int POSTS = 50;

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

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void manyThreadsPostingForTwoTenantsKeepEachTenantBalanced() throws Exception {
		Tenant first = newTenant();
		Tenant second = newTenant();
		List<Callable<UUID>> posts = new ArrayList<>();
		long firstSum = 0;
		long secondSum = 0;
		for (int i = 0; i < POSTS; i++) {
			int amount = 1000 + i * 7;
			firstSum += amount;
			posts.add(() -> ledger.post(first.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, amount));
			// The second tenant posts a different amount, in the same rush.
			secondSum += amount + 1;
			posts.add(() -> ledger.post(second.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, amount + 1));
		}

		runTogether(posts);

		assertEveryTransactionBalances(first);
		assertEveryTransactionBalances(second);
		// Each tenant has only its own money.
		assertThat(ledger.balance(first.getId(), LedgerAccount.CASH)).isEqualTo(firstSum);
		assertThat(ledger.balance(second.getId(), LedgerAccount.CASH)).isEqualTo(secondSum);
		assertThat(ledger.total(first.getId())).isZero();
		assertThat(ledger.total(second.getId())).isZero();
		assertThat(rowsOf(first)).isEqualTo(POSTS * 2);
		assertThat(rowsOf(second)).isEqualTo(POSTS * 2);
	}

	@Test
	void postsPartRefundsAndReversalsAtTheSameMomentStayBalanced() throws Exception {
		Tenant tenant = newTenant();
		int[] amounts = new int[POSTS];
		List<Callable<UUID>> posts = new ArrayList<>();
		for (int i = 0; i < POSTS; i++) {
			int amount = 1000 + i * 7;
			amounts[i] = amount;
			posts.add(() -> ledger.post(tenant.getId(), LedgerAccount.CASH, LedgerAccount.TICKET_REVENUE, amount));
		}
		List<UUID> payments = runTogether(posts);

		// Now, all at the same moment: every even payment is reversed, and each of those twice, so one of
		// the two must be refused. Every odd payment gets a part refund of half its amount.
		List<Callable<String>> work = new ArrayList<>();
		long expectedCash = 0;
		for (int i = 0; i < POSTS; i++) {
			UUID payment = payments.get(i);
			if (i % 2 == 0) {
				work.add(() -> reverse(tenant, payment));
				work.add(() -> reverse(tenant, payment));
			}
			else {
				int refund = amounts[i] / 2;
				work.add(() -> {
					ledger.post(tenant.getId(), LedgerAccount.TICKET_REVENUE, LedgerAccount.CASH, refund);
					return "refunded";
				});
				expectedCash += amounts[i] - refund;
			}
		}
		List<String> results = runTogether(work);

		// 25 payments were reversed once, the 25 second attempts were refused, and 25 got a part refund.
		assertThat(results.stream().filter("reversed"::equals).count()).isEqualTo(POSTS / 2);
		assertThat(results.stream().filter("refused"::equals).count()).isEqualTo(POSTS / 2);
		assertThat(results.stream().filter("refunded"::equals).count()).isEqualTo(POSTS / 2);

		assertEveryTransactionBalances(tenant);
		assertThat(ledger.total(tenant.getId())).isZero();
		// The reversed payments are gone. Only the odd payments, less their part refunds, are left.
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.CASH)).isEqualTo(expectedCash);
		assertThat(ledger.balance(tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(-expectedCash);
		// 50 payments, 25 reversals and 25 part refunds, two rows each.
		assertThat(rowsOf(tenant)).isEqualTo((POSTS + POSTS / 2 + POSTS / 2) * 2);
	}

	/** Reverses a payment, and tells whether this attempt was the one that did it. */
	private String reverse(Tenant tenant, UUID payment) {
		try {
			ledger.reverse(tenant.getId(), payment);
			return "reversed";
		}
		catch (ApiException e) {
			return "refused";
		}
	}

	/** Every transaction of the tenant has exactly two rows and adds up to zero. */
	private void assertEveryTransactionBalances(Tenant tenant) {
		List<Map<String, Object>> broken = jdbc.queryForList("""
				SELECT transaction_id FROM ledger_entries WHERE tenant_id = ?
				GROUP BY transaction_id HAVING sum(amount_cents) <> 0 OR count(*) <> 2
				""", tenant.getId());
		assertThat(broken).isEmpty();
	}

	/** Runs all tasks on several threads, released at the same moment, and returns their results in order. */
	private <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(16);
		try {
			CountDownLatch go = new CountDownLatch(1);
			List<Future<T>> futures = new ArrayList<>();
			for (Callable<T> task : tasks) {
				futures.add(pool.submit(() -> {
					go.await();
					return task.call();
				}));
			}
			go.countDown();
			List<T> results = new ArrayList<>();
			for (Future<T> future : futures) {
				// A task that threw shows its error here, so an unexpected failure fails the test.
				results.add(future.get(60, TimeUnit.SECONDS));
			}
			return results;
		}
		finally {
			pool.shutdownNow();
		}
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "ledger-balanced-" + UUID.randomUUID()));
	}

	private int rowsOf(Tenant tenant) {
		return jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE tenant_id = ?", Integer.class,
				tenant.getId());
	}
}
