package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.HoldService;
import com.allocata.core.event.EventRepository;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxStatus;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.allocata.core.waitlist.WaitlistEntry;
import com.allocata.core.waitlist.WaitlistEntryRepository;
import com.allocata.core.waitlist.WaitlistPromotionService;
import com.allocata.core.waitlist.WaitlistStatus;

import tools.jackson.databind.json.JsonMapper;

/**
 * Promoting the first buyer in line on a real PostgreSQL: the buyer who waited longest is
 * promoted, the order is kept, an empty line is fine, the outbox event is written, and promotions
 * at the same moment take different buyers. All data here is fake.
 *
 * <p>No test runs in a transaction of its own, because the service opens its own and the last
 * test uses several threads. Each test cleans up after itself.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ WaitlistPromotionService.class, OutboxWriter.class, WaitlistPromotionTest.JsonConfig.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class WaitlistPromotionTest {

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

	/** A sliced data test has no Jackson setup, so the writer gets a plain one. */
	@TestConfiguration
	static class JsonConfig {
		@Bean
		JsonMapper jsonMapper() {
			return JsonMapper.builder().build();
		}
	}

	/** The seat that was freed. The hold is mocked here, so it does not have to exist. */
	private static final UUID SEAT = UUID.randomUUID();

	@Autowired
	private WaitlistPromotionService promotion;

	@Autowired
	private WaitlistEntryRepository entries;

	@Autowired
	private OutboxEventRepository outbox;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	// The real hold needs Redis. These tests are about the promotion, so the hold always succeeds
	// here. The real hold is tested in WaitlistClaimWindowTest.
	@MockitoBean
	private HoldService holds;

	@BeforeEach
	void holdsAlwaysSucceed() {
		when(holds.holdForPromotion(any(), any(), any(), any(), any())).thenAnswer(call -> {
			SeatHold hold = new SeatHold(call.getArgument(0), call.getArgument(2), call.getArgument(3),
					Instant.now().plus(1, ChronoUnit.HOURS));
			ReflectionTestUtils.setField(hold, "id", UUID.randomUUID());
			return Optional.of(hold);
		});
	}

	@AfterEach
	void clean() {
		outbox.deleteAll();
		entries.deleteAll();
		events.deleteAll();
		users.deleteAll();
		tenants.deleteAll();
	}

	@Test
	void theBuyerWhoWaitedLongestIsPromoted() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry first = join(tenant, event);
		WaitlistEntry second = join(tenant, event);

		Optional<WaitlistEntry> promoted = promotion.promoteNext(tenant.getId(), event.getId(), SEAT);

		assertThat(promoted).isPresent();
		assertThat(promoted.get().getId()).isEqualTo(first.getId());
		assertThat(statusOf(first)).isEqualTo(WaitlistStatus.PROMOTED);
		assertThat(statusOf(second)).isEqualTo(WaitlistStatus.WAITING);
	}

	@Test
	void eachPromotionTakesTheNextBuyerInOrder() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry first = join(tenant, event);
		WaitlistEntry second = join(tenant, event);
		WaitlistEntry third = join(tenant, event);

		List<UUID> promotedInOrder = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			promotedInOrder.add(promotion.promoteNext(tenant.getId(), event.getId(), SEAT).orElseThrow().getId());
		}

		assertThat(promotedInOrder).containsExactly(first.getId(), second.getId(), third.getId());
	}

	@Test
	void anEmptyLineIsFine() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);

		assertThat(promotion.promoteNext(tenant.getId(), event.getId(), SEAT)).isEmpty();

		// Once everybody is promoted, asking again finds nobody and writes nothing more.
		join(tenant, event);
		promotion.promoteNext(tenant.getId(), event.getId(), SEAT);
		assertThat(promotion.promoteNext(tenant.getId(), event.getId(), SEAT)).isEmpty();
		assertThat(outboxOf(tenant)).hasSize(1);
	}

	@Test
	void aBuyerAlreadyPromotedIsSkipped() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry promotedFirst = join(tenant, event);
		WaitlistEntry waiting = join(tenant, event);
		promotion.promoteNext(tenant.getId(), event.getId(), SEAT);

		// The first buyer is now PROMOTED, so the next promotion goes to the one behind.
		Optional<WaitlistEntry> next = promotion.promoteNext(tenant.getId(), event.getId(), SEAT);

		assertThat(statusOf(promotedFirst)).isEqualTo(WaitlistStatus.PROMOTED);
		assertThat(next.orElseThrow().getId()).isEqualTo(waiting.getId());
	}

	@Test
	void aPromotionWritesOneOutboxEventWithIdsOnly() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry entry = join(tenant, event);

		promotion.promoteNext(tenant.getId(), event.getId(), SEAT);

		List<OutboxEvent> written = outboxOf(tenant);
		assertThat(written).hasSize(1);
		OutboxEvent saved = written.get(0);
		assertThat(saved.getEventType()).isEqualTo(OutboxEventTypes.WAITLIST_PROMOTED);
		assertThat(saved.getAggregateId()).isEqualTo(entry.getId());
		assertThat(saved.getStatus()).isEqualTo(OutboxStatus.PENDING);
		assertThat(saved.getPayload())
				.contains(entry.getId().toString(), event.getId().toString(), entry.getUserId().toString());
		assertThat(saved.getPayload()).doesNotContain("@");
	}

	@Test
	void anotherTenantsLineIsNotTouched() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry entry = join(tenant, event);

		assertThat(promotion.promoteNext(newTenant().getId(), event.getId(), SEAT)).isEmpty();

		assertThat(statusOf(entry)).isEqualTo(WaitlistStatus.WAITING);
	}

	@Test
	void promotionsAtTheSameMomentTakeDifferentBuyers() throws Exception {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		int buyers = 6;
		List<UUID> joined = new ArrayList<>();
		for (int i = 0; i < buyers; i++) {
			joined.add(join(tenant, event).getId());
		}

		// Every promotion waits at the gate and they all go together.
		CountDownLatch gate = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(buyers);
		List<Future<Optional<WaitlistEntry>>> results = new ArrayList<>();
		for (int i = 0; i < buyers; i++) {
			results.add(pool.submit(() -> {
				gate.await();
				return promotion.promoteNext(tenant.getId(), event.getId(), SEAT);
			}));
		}
		gate.countDown();
		List<UUID> promoted = new ArrayList<>();
		for (Future<Optional<WaitlistEntry>> result : results) {
			promoted.add(result.get(30, TimeUnit.SECONDS).orElseThrow().getId());
		}
		pool.shutdown();

		// Six promotions, six different buyers, none twice and none missed.
		assertThat(promoted).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(joined);
		assertThat(outboxOf(tenant)).hasSize(buyers);
	}

	// Helpers

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "promo-" + UUID.randomUUID().toString().substring(0, 8)));
	}

	private Event newEvent(Tenant tenant) {
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		return events.save(event);
	}

	/** A new buyer joins the line. Entries are saved one after another, so their order is the order of joining. */
	private WaitlistEntry join(Tenant tenant, Event event) {
		User buyer = users.save(new User(tenant.getId(), "buyer-" + UUID.randomUUID() + "@example.com", UserRole.BUYER));
		return entries.saveAndFlush(new WaitlistEntry(tenant.getId(), event.getId(), buyer.getId()));
	}

	private WaitlistStatus statusOf(WaitlistEntry entry) {
		return entries.findById(entry.getId()).orElseThrow().getStatus();
	}

	private List<OutboxEvent> outboxOf(Tenant tenant) {
		return outbox.findAll().stream().filter(written -> written.getTenantId().equals(tenant.getId())).toList();
	}
}
