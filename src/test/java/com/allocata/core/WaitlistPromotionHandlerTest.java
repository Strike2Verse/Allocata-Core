package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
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
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.queue.DeduplicatingOutboxEventHandler;
import com.allocata.core.queue.EventDeduplicator;
import com.allocata.core.queue.OutboxEventHandler;
import com.allocata.core.queue.ReceivedEvent;
import com.allocata.core.queue.RoutingOutboxEventHandler;
import com.allocata.core.queue.WaitlistPromotionHandler;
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
 * Promoting from events, on a real PostgreSQL: an ended hold promotes one buyer of its event, the
 * same event twice promotes once, and other event types change nothing. All data here is fake.
 *
 * <p>The handler under test is wrapped in the deduplicating handler, as the app does, so the
 * repeat is skipped the way a repeated message is. No test runs in a transaction of its own,
 * because the wrapper opens one. Each test cleans up after itself.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ WaitlistPromotionService.class, OutboxWriter.class, EventDeduplicator.class,
		WaitlistPromotionHandlerTest.JsonConfig.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class WaitlistPromotionHandlerTest {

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

	/** A sliced data test has no Jackson setup, so the writer and the handler get a plain one. */
	@TestConfiguration
	static class JsonConfig {
		@Bean
		JsonMapper jsonMapper() {
			return JsonMapper.builder().build();
		}
	}

	@Autowired
	private WaitlistPromotionService promotion;

	@Autowired
	private EventDeduplicator deduplicator;

	@Autowired
	private JsonMapper json;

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

	@Autowired
	private JdbcTemplate jdbc;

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
		jdbc.update("DELETE FROM processed_events");
		outbox.deleteAll();
		entries.deleteAll();
		events.deleteAll();
		users.deleteAll();
		tenants.deleteAll();
	}

	@Test
	void anExpiredHoldPromotesTheFirstBuyerOfItsEvent() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry first = join(tenant, event);
		WaitlistEntry second = join(tenant, event);

		handler().handle(ended(OutboxEventTypes.HOLD_EXPIRED, tenant, event));

		assertThat(statusOf(first)).isEqualTo(WaitlistStatus.PROMOTED);
		assertThat(statusOf(second)).isEqualTo(WaitlistStatus.WAITING);
	}

	@Test
	void aReleasedHoldPromotesOneBuyerToo() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry first = join(tenant, event);
		WaitlistEntry second = join(tenant, event);

		handler().handle(ended(OutboxEventTypes.HOLD_RELEASED, tenant, event));

		assertThat(statusOf(first)).isEqualTo(WaitlistStatus.PROMOTED);
		assertThat(statusOf(second)).isEqualTo(WaitlistStatus.WAITING);
	}

	@Test
	void theSameEventTwicePromotesOnce() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry first = join(tenant, event);
		WaitlistEntry second = join(tenant, event);
		ReceivedEvent ended = ended(OutboxEventTypes.HOLD_EXPIRED, tenant, event);

		// The relay sends at least once, so the same message can arrive twice.
		handler().handle(ended);
		handler().handle(ended);

		assertThat(statusOf(first)).isEqualTo(WaitlistStatus.PROMOTED);
		assertThat(statusOf(second)).isEqualTo(WaitlistStatus.WAITING);
	}

	@Test
	void twoDifferentEndedHoldsPromoteTwoBuyers() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry first = join(tenant, event);
		WaitlistEntry second = join(tenant, event);

		handler().handle(ended(OutboxEventTypes.HOLD_EXPIRED, tenant, event));
		handler().handle(ended(OutboxEventTypes.HOLD_RELEASED, tenant, event));

		assertThat(statusOf(first)).isEqualTo(WaitlistStatus.PROMOTED);
		assertThat(statusOf(second)).isEqualTo(WaitlistStatus.PROMOTED);
	}

	@Test
	void otherEventTypesChangeNothing() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);
		WaitlistEntry first = join(tenant, event);

		for (String type : List.of(OutboxEventTypes.HOLD_CREATED, OutboxEventTypes.ORDER_CREATED,
				OutboxEventTypes.ORDER_CANCELLED, OutboxEventTypes.WAITLIST_PROMOTED)) {
			handler().handle(ended(type, tenant, event));
		}

		assertThat(statusOf(first)).isEqualTo(WaitlistStatus.WAITING);
	}

	@Test
	void anEndedHoldWithNobodyWaitingIsFine() {
		Tenant tenant = newTenant();
		Event event = newEvent(tenant);

		handler().handle(ended(OutboxEventTypes.HOLD_EXPIRED, tenant, event));

		assertThat(entries.count()).isZero();
	}

	@Test
	void anEndedHoldWithoutAnEventIdCannotWorkAndFails() {
		Tenant tenant = newTenant();
		ReceivedEvent broken = new ReceivedEvent(OutboxEventTypes.HOLD_EXPIRED, UUID.randomUUID().toString(),
				tenant.getId().toString(), "{}");

		assertThatThrownBy(() -> handler().handle(broken)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void theRouterGivesEveryHandlerTheEventInOrder() {
		List<String> calls = new ArrayList<>();
		OutboxEventHandler first = event -> calls.add("first " + event.type());
		OutboxEventHandler second = event -> calls.add("second " + event.type());

		new RoutingOutboxEventHandler(List.of(first, second))
				.handle(new ReceivedEvent("HOLD_EXPIRED", "id", "tenant", "{}"));

		assertThat(calls).containsExactly("first HOLD_EXPIRED", "second HOLD_EXPIRED");
	}

	// Helpers

	/** The handler the way the app builds it: the promotion, wrapped so a repeated event is skipped. */
	private OutboxEventHandler handler() {
		return new DeduplicatingOutboxEventHandler(new WaitlistPromotionHandler(promotion, json), deduplicator);
	}

	/** An event as the consumer receives it. The same arguments give a new id, so build it once to repeat it. */
	private ReceivedEvent ended(String type, Tenant tenant, Event event) {
		String payload = "{\"event_id\":\"" + event.getId() + "\",\"seat_id\":\"" + UUID.randomUUID()
				+ "\",\"buyer_id\":\"" + UUID.randomUUID() + "\",\"hold_id\":\"" + UUID.randomUUID() + "\"}";
		return new ReceivedEvent(type, UUID.randomUUID().toString(), tenant.getId().toString(), payload);
	}

	private Tenant newTenant() {
		return tenants.save(new Tenant("Fake Arena", "handler-" + UUID.randomUUID().toString().substring(0, 8)));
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
}
