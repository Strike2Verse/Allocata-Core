package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.charge.ChargeRepository;
import com.allocata.core.charge.ChargeService;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import tools.jackson.databind.json.JsonMapper;

/**
 * Repeating a payment request, on a real PostgreSQL: the same key and order give the first charge
 * back and change nothing, a key cannot be used for another order, and a new key cannot pay an
 * order twice. Each test has its own tenant, because the ledger cannot delete rows. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ ChargeService.class, LedgerService.class, OutboxWriter.class, ChargeRepeatTest.JsonConfig.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class ChargeRepeatTest {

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

	/** A sliced data test has no Jackson setup, so the outbox writer gets a plain one. */
	@TestConfiguration
	static class JsonConfig {
		@Bean
		JsonMapper jsonMapper() {
			return JsonMapper.builder().build();
		}
	}

	@Autowired
	private ChargeService service;

	@Autowired
	private LedgerService ledger;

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
	private OutboxEventRepository outbox;

	@Test
	void theSameKeyAndOrderReturnsTheFirstChargeAndChangesNothing() {
		Setup s = newOrder(5000);

		ChargeService.Result first = service.charge(s.buyer, s.order.getId(), "key-1");
		ChargeService.Result second = service.charge(s.buyer, s.order.getId(), "key-1");
		ChargeService.Result third = service.charge(s.buyer, s.order.getId(), "key-1");

		assertThat(first.repeated()).isFalse();
		assertThat(second.repeated()).isTrue();
		assertThat(third.repeated()).isTrue();
		assertThat(second.charge().getId()).isEqualTo(first.charge().getId());
		assertThat(third.charge().getId()).isEqualTo(first.charge().getId());
		assertThat(charges.findAll().stream().filter(c -> c.getTenantId().equals(s.tenant.getId()))).hasSize(1);
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isEqualTo(5000);
		assertThat(outbox.findAll().stream().filter(e -> e.getTenantId().equals(s.tenant.getId()))).hasSize(1);
	}

	@Test
	void aKeyCannotBeUsedForAnotherOrder() {
		Setup s = newOrder(5000);
		Order second = newOrderFor(s, "A2", 3000);
		service.charge(s.buyer, s.order.getId(), "key-1");

		assertThatThrownBy(() -> service.charge(s.buyer, second.getId(), "key-1"))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));

		assertThat(orders.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isEqualTo(5000);
	}

	@Test
	void aNewKeyCannotPayAnOrderThatIsAlreadyPaid() {
		Setup s = newOrder(5000);
		service.charge(s.buyer, s.order.getId(), "key-1");

		assertThatThrownBy(() -> service.charge(s.buyer, s.order.getId(), "key-2"))
				.isInstanceOfSatisfying(ApiException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE_TRANSITION));

		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isEqualTo(5000);
		assertThat(charges.findByOrderId(s.order.getId()).orElseThrow().getIdempotencyKey()).isEqualTo("key-1");
	}

	@Test
	void theSameKeyOfAnotherBuyerIsAnotherKey() {
		Setup s = newOrder(5000);
		User other = users.save(new User(s.tenant.getId(), "other@example.com", UserRole.BUYER));
		CurrentUser otherBuyer = new CurrentUser(other.getId(), s.tenant.getId(), UserRole.BUYER);
		Order otherOrder = newOrderFor(s, otherBuyer, "A2", 3000);

		ChargeService.Result mine = service.charge(s.buyer, s.order.getId(), "key-1");
		ChargeService.Result theirs = service.charge(otherBuyer, otherOrder.getId(), "key-1");

		assertThat(mine.repeated()).isFalse();
		assertThat(theirs.repeated()).isFalse();
		assertThat(theirs.charge().getId()).isNotEqualTo(mine.charge().getId());
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isEqualTo(8000);
	}

	/** A buyer with a pending order for a held seat, in a tenant of its own. */
	private Setup newOrder(int priceCents) {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User user = users.save(new User(tenant.getId(), "buyer@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		CurrentUser buyer = new CurrentUser(user.getId(), tenant.getId(), UserRole.BUYER);
		Setup partial = new Setup(tenant, buyer, event, null);
		return new Setup(tenant, buyer, event, newOrderFor(partial, buyer, "A1", priceCents));
	}

	/** Another pending order of the same buyer, for another seat of the same event. */
	private Order newOrderFor(Setup s, String label, int priceCents) {
		return newOrderFor(s, s.buyer, label, priceCents);
	}

	private Order newOrderFor(Setup s, CurrentUser buyer, String label, int priceCents) {
		Seat seat = new Seat(s.tenant.getId(), s.event.getId(), label, priceCents);
		seat.hold();
		seats.save(seat);
		SeatHold hold = holds.save(new SeatHold(s.tenant.getId(), seat.getId(), buyer.userId(),
				Instant.now().plus(5, ChronoUnit.MINUTES)));
		return orders.save(new Order(s.tenant.getId(), buyer.userId(), seat.getId(), hold.getId(), priceCents));
	}

	private record Setup(Tenant tenant, CurrentUser buyer, Event event, Order order) {
	}
}
