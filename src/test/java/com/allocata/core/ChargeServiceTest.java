package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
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
import com.allocata.core.charge.Charge;
import com.allocata.core.charge.ChargeRepository;
import com.allocata.core.charge.ChargeService;
import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.ledger.LedgerAccount;
import com.allocata.core.ledger.LedgerService;
import com.allocata.core.order.Order;
import com.allocata.core.order.OrderRepository;
import com.allocata.core.order.OrderStatus;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventRepository;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.outbox.OutboxWriter;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.seat.SeatStatus;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import tools.jackson.databind.json.JsonMapper;

/**
 * Paying an order, on a real PostgreSQL: the order, hold, seat, ledger and outbox change together,
 * and every refusal changes nothing. Each test has its own tenant, because the ledger cannot delete
 * rows. No test runs in a transaction of its own, because the service opens its own. All data is fake.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ ChargeService.class, LedgerService.class, OutboxWriter.class, ChargeServiceTest.JsonConfig.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class ChargeServiceTest {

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
	void payingChangesOrderHoldSeatAndLedgerTogether() {
		Setup s = newOrder(5000, Instant.now().plus(5, ChronoUnit.MINUTES));

		Charge charge = service.charge(s.buyer, s.order.getId(), "key-1").charge();

		assertThat(charge.getAmountCents()).isEqualTo(5000);
		assertThat(charge.getLedgerTransactionId()).isNotNull();
		assertThat(orders.findById(s.order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
		assertThat(holds.findById(s.hold.getId()).orElseThrow().getStatus()).isEqualTo(HoldStatus.CONVERTED);
		assertThat(seats.findById(s.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.SOLD);
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isEqualTo(5000);
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.TICKET_REVENUE)).isEqualTo(-5000);
		assertThat(ledger.total(s.tenant.getId())).isZero();
	}

	@Test
	void payingWritesOneOrderPaidEventWithIdsOnly() {
		Setup s = newOrder(5000, Instant.now().plus(5, ChronoUnit.MINUTES));

		service.charge(s.buyer, s.order.getId(), "key-1");

		List<OutboxEvent> written = outboxOf(s);
		assertThat(written).hasSize(1);
		assertThat(written.get(0).getEventType()).isEqualTo(OutboxEventTypes.ORDER_PAID);
		assertThat(written.get(0).getPayload()).contains(s.order.getId().toString()).contains("5000")
				.doesNotContain("@");
	}

	@Test
	void aFreeOrderIsPaidWithoutALedgerPosting() {
		Setup s = newOrder(0, Instant.now().plus(5, ChronoUnit.MINUTES));

		Charge charge = service.charge(s.buyer, s.order.getId(), "key-1").charge();

		assertThat(charge.getAmountCents()).isZero();
		assertThat(charge.getLedgerTransactionId()).isNull();
		assertThat(orders.findById(s.order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
		assertThat(seats.findById(s.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.SOLD);
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isZero();
	}

	@Test
	void anOrderThatIsNotTheBuyersIsNotFound() {
		Setup s = newOrder(5000, Instant.now().plus(5, ChronoUnit.MINUTES));
		User other = users.save(new User(s.tenant.getId(), "other@example.com", UserRole.BUYER));
		CurrentUser otherBuyer = new CurrentUser(other.getId(), s.tenant.getId(), UserRole.BUYER);
		Tenant otherTenant = tenants.save(new Tenant("Other Tenant", "tenant-" + UUID.randomUUID()));
		CurrentUser stranger = new CurrentUser(s.buyer.userId(), otherTenant.getId(), UserRole.BUYER);

		assertRefused(() -> service.charge(otherBuyer, s.order.getId(), "key-1"), ErrorCode.NOT_FOUND);
		assertRefused(() -> service.charge(stranger, s.order.getId(), "key-1"), ErrorCode.NOT_FOUND);
		assertRefused(() -> service.charge(s.buyer, UUID.randomUUID(), "key-1"), ErrorCode.NOT_FOUND);
		assertNothingChanged(s);
	}

	@Test
	void anExpiredHoldCannotBePaid() {
		Setup s = newOrder(5000, Instant.now().minus(1, ChronoUnit.MINUTES));

		assertRefused(() -> service.charge(s.buyer, s.order.getId(), "key-1"), ErrorCode.HOLD_EXPIRED);

		assertNothingChanged(s);
	}

	@Test
	void aCancelledOrderCannotBePaid() {
		Setup s = newOrder(5000, Instant.now().plus(5, ChronoUnit.MINUTES));
		Order order = orders.findById(s.order.getId()).orElseThrow();
		order.cancel();
		orders.save(order);

		assertRefused(() -> service.charge(s.buyer, s.order.getId(), "key-1"), ErrorCode.INVALID_STATE_TRANSITION);

		assertThat(ledger.total(s.tenant.getId())).isZero();
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isZero();
		assertThat(seats.findById(s.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.HELD);
	}

	@Test
	void anEventThatIsNotOnSaleCannotBePaid() {
		Setup s = newOrder(5000, Instant.now().plus(5, ChronoUnit.MINUTES));
		Event event = events.findById(s.event.getId()).orElseThrow();
		event.close();
		events.save(event);

		assertRefused(() -> service.charge(s.buyer, s.order.getId(), "key-1"), ErrorCode.INVALID_STATE_TRANSITION);

		assertNothingChanged(s);
	}

	@Test
	void aSecondPaymentWithAnotherKeyIsRefusedAndMovesNoMoney() {
		Setup s = newOrder(5000, Instant.now().plus(5, ChronoUnit.MINUTES));
		service.charge(s.buyer, s.order.getId(), "key-1");

		assertRefused(() -> service.charge(s.buyer, s.order.getId(), "key-2"), ErrorCode.INVALID_STATE_TRANSITION);

		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isEqualTo(5000);
		assertThat(charges.findByOrderId(s.order.getId())).isPresent();
		assertThat(outboxOf(s)).hasSize(1);
	}

	@Test
	void aBadKeyIsRefusedBeforeAnythingHappens() {
		Setup s = newOrder(5000, Instant.now().plus(5, ChronoUnit.MINUTES));

		assertRefused(() -> service.charge(s.buyer, s.order.getId(), "not valid!"), ErrorCode.VALIDATION_FAILED);
		assertRefused(() -> service.charge(s.buyer, s.order.getId(), ""), ErrorCode.VALIDATION_FAILED);

		assertNothingChanged(s);
	}

	private void assertRefused(Runnable call, ErrorCode code) {
		assertThatThrownBy(call::run).isInstanceOfSatisfying(ApiException.class,
				e -> assertThat(e.code()).isEqualTo(code));
	}

	/** Nothing was paid: the order is pending, the seat is held, and there is no charge, ledger row or event. */
	private void assertNothingChanged(Setup s) {
		assertThat(orders.findById(s.order.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
		assertThat(seats.findById(s.seat.getId()).orElseThrow().getStatus()).isEqualTo(SeatStatus.HELD);
		assertThat(charges.findByOrderId(s.order.getId())).isEmpty();
		assertThat(ledger.balance(s.tenant.getId(), LedgerAccount.CASH)).isZero();
		assertThat(outboxOf(s)).isEmpty();
	}

	private List<OutboxEvent> outboxOf(Setup s) {
		return outbox.findAll().stream().filter(written -> written.getTenantId().equals(s.tenant.getId())).toList();
	}

	/** A buyer with a pending order for a held seat, in a tenant of its own. */
	private Setup newOrder(int priceCents, Instant holdExpiresAt) {
		Tenant tenant = tenants.save(new Tenant("Test Tenant", "tenant-" + UUID.randomUUID()));
		User user = users.save(new User(tenant.getId(), "buyer@example.com", UserRole.BUYER));
		Event event = new Event(tenant.getId(), "Test Show", "Test Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = new Seat(tenant.getId(), event.getId(), "A1", priceCents);
		seat.hold();
		seats.save(seat);
		SeatHold hold = holds.save(new SeatHold(tenant.getId(), seat.getId(), user.getId(), holdExpiresAt));
		Order order = orders.save(new Order(tenant.getId(), user.getId(), seat.getId(), hold.getId(), priceCents));
		return new Setup(tenant, new CurrentUser(user.getId(), tenant.getId(), UserRole.BUYER), event, seat, hold,
				order);
	}

	private record Setup(Tenant tenant, CurrentUser buyer, Event event, Seat seat, SeatHold hold, Order order) {
	}
}
