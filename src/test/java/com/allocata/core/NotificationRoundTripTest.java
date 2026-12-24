package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.allocata.core.event.Event;
import com.allocata.core.event.EventRepository;
import com.allocata.core.hold.FreeSeatLoader;
import com.allocata.core.hold.HoldReleaseService;
import com.allocata.core.hold.HoldService;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.notification.FakeNotificationProvider;
import com.allocata.core.notification.Notification;
import com.allocata.core.queue.RabbitTopologyConfig;
import com.allocata.core.seat.Seat;
import com.allocata.core.seat.SeatRepository;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;
import com.allocata.core.waitlist.WaitlistService;

/**
 * A promoted buyer is told, on throwaway Postgres, Redis and RabbitMQ containers, with nothing
 * called by hand after the release. The only seat is held and a buyer waits. The holder lets go,
 * the buyer is promoted, and the promotion event goes through the outbox, RabbitMQ, the consumer,
 * the retries and the circuit breaker to the fake provider. The retry waits are short so the test
 * is quick. All data is fake.
 */
@SpringBootTest(properties = { "allocata.jwt.secret=test-only-secret-with-at-least-32-characters",
		// The relay runs often, it sends to RabbitMQ, and the consumer is on, which the test
		// settings turn off for the other tests.
		"allocata.outbox.relay-delay=200ms", "allocata.outbox.publisher=rabbit", "allocata.queue.consumer-enabled=true",
		// 5 tries in all (the first and 4 retries), waiting 200, 400, 800 and 1000 ms.
		"spring.rabbitmq.listener.simple.retry.enabled=true", "spring.rabbitmq.listener.simple.retry.max-retries=4",
		"spring.rabbitmq.listener.simple.retry.initial-interval=200ms",
		"spring.rabbitmq.listener.simple.retry.multiplier=2", "spring.rabbitmq.listener.simple.retry.max-interval=1s" })
@Testcontainers
class NotificationRoundTripTest {

	// Same images as docker-compose.yml, so the test matches the real services.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

	@Container
	static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4-alpine")
			.withExposedPorts(5672)
			.waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

	/** Points the app and Flyway at the containers instead of the local stack. */
	@DynamicPropertySource
	static void serviceProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
		registry.add("spring.data.redis.host", REDIS::getHost);
		registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
		registry.add("spring.rabbitmq.host", RABBIT::getHost);
		registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
		registry.add("spring.rabbitmq.username", () -> "guest");
		registry.add("spring.rabbitmq.password", () -> "guest");
	}

	@Autowired
	private HoldService holdService;

	@Autowired
	private HoldReleaseService releaseService;

	@Autowired
	private WaitlistService waitlist;

	@Autowired
	private FreeSeatLoader loader;

	@Autowired
	private FakeNotificationProvider provider;

	@Autowired
	private RabbitTemplate rabbit;

	@Autowired
	private AmqpAdmin admin;

	@Autowired
	private TenantRepository tenants;

	@Autowired
	private UserRepository users;

	@Autowired
	private EventRepository events;

	@Autowired
	private SeatRepository seats;

	/** A buyer who waits for the only seat of an event, and the holder who can let it go. */
	private record Waiting(User buyer, CurrentUser holder, SeatHold hold) {
	}

	@BeforeEach
	void startClean() {
		provider.reset();
		admin.purgeQueue(RabbitTopologyConfig.DEAD_LETTER_QUEUE);
	}

	@Test
	void aPromotedBuyerGetsExactlyOneMessageEvenWhenTheProviderFailsTheFirstTries() {
		Waiting waiting = aBuyerWaitsForTheOnlySeat();
		provider.setDown(true);

		releaseService.release(waiting.holder(), waiting.hold().getId());

		// The buyer is promoted and the first sends fail. The breaker is not tripped by so few
		// failures, so the consumer tries the message again after a wait.
		Awaitility.await().atMost(Duration.ofSeconds(60)).until(() -> provider.failedSends() >= 2);
		provider.setDown(false);

		// A retry works, and the buyer has exactly one message, to their own address.
		Awaitility.await().atMost(Duration.ofSeconds(60)).until(() -> sentTo(waiting.buyer()).size() == 1);
		Notification message = sentTo(waiting.buyer()).get(0);
		assertThat(message.text()).contains("A seat is held for you until");
		// No second message arrives later, and nothing was given up on.
		Awaitility.await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10))
				.until(() -> sentTo(waiting.buyer()).size() == 1);
		assertThat(rabbit.receive(RabbitTopologyConfig.DEAD_LETTER_QUEUE, 500)).isNull();
	}

	@Test
	void aProviderThatStaysDownSendsThePromotionToTheDeadLetterQueueAfterFiveTries() {
		Waiting waiting = aBuyerWaitsForTheOnlySeat();
		provider.setDown(true);

		releaseService.release(waiting.holder(), waiting.hold().getId());

		// After the 5 tries the consumer gives the message up, and it waits in the dead-letter queue.
		AtomicReference<Message> dead = new AtomicReference<>();
		Awaitility.await().atMost(Duration.ofSeconds(60)).until(() -> {
			Message message = rabbit.receive(RabbitTopologyConfig.DEAD_LETTER_QUEUE, 500);
			dead.set(message);
			return message != null;
		});
		assertThat(new String(dead.get().getBody(), StandardCharsets.UTF_8)).contains(waiting.buyer().getId().toString());

		// There were 5 tries in all, and no message went out.
		assertThat(provider.failedSends()).isEqualTo(5);
		assertThat(provider.totalSent()).isZero();
	}

	/** An event with one seat that is held, and a buyer in the waitlist line for it. */
	private Waiting aBuyerWaitsForTheOnlySeat() {
		Tenant tenant = tenants.save(new Tenant("Fake Arena", "notify-trip-" + UUID.randomUUID()));
		Event event = new Event(tenant.getId(), "Fake Show", "Fake Hall", Instant.now().plus(30, ChronoUnit.DAYS));
		event.putOnSale();
		events.save(event);
		Seat seat = seats.save(new Seat(tenant.getId(), event.getId(), "A1", 5000));
		loader.load();
		User holderUser = newBuyer(tenant);
		User buyer = newBuyer(tenant);
		CurrentUser holder = new CurrentUser(holderUser.getId(), tenant.getId(), UserRole.BUYER);

		SeatHold hold = holdService.hold(holder, event.getId(), seat.getId());
		waitlist.join(new CurrentUser(buyer.getId(), tenant.getId(), UserRole.BUYER), event.getId());
		return new Waiting(buyer, holder, hold);
	}

	private User newBuyer(Tenant tenant) {
		return users.save(new User(tenant.getId(), "buyer-" + UUID.randomUUID() + "@example.com", UserRole.BUYER));
	}

	private List<Notification> sentTo(User buyer) {
		return provider.sentMessages().stream().filter(message -> message.recipient().equals(buyer.getEmail())).toList();
	}
}
