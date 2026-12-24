package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.allocata.core.breaker.BreakerProperties;
import com.allocata.core.breaker.CircuitBreakerFactory;
import com.allocata.core.breaker.CircuitOpenException;
import com.allocata.core.notification.FakeNotificationProvider;
import com.allocata.core.notification.Notification;
import com.allocata.core.notification.NotificationException;
import com.allocata.core.notification.NotificationSender;
import com.allocata.core.outbox.OutboxEventTypes;
import com.allocata.core.queue.NotificationHandler;
import com.allocata.core.queue.ReceivedEvent;
import com.allocata.core.user.User;
import com.allocata.core.user.UserRepository;
import com.allocata.core.user.UserRole;

import tools.jackson.databind.json.JsonMapper;

/**
 * The handler that tells a promoted buyer about their seat. The user table is a mock and the
 * provider is the fake one, so no database or Spring is needed. All data here is fake.
 */
class NotificationHandlerTest {

	private static final String EXPIRES_AT = "2030-01-03T10:00:00Z";

	private final UUID tenantId = UUID.randomUUID();
	private final UUID buyerId = UUID.randomUUID();
	private final UserRepository users = mock(UserRepository.class);
	private final FakeNotificationProvider provider = new FakeNotificationProvider();
	private final CircuitBreakerFactory breakers = new CircuitBreakerFactory(new BreakerProperties(), new MovableClock());
	private final NotificationHandler handler = new NotificationHandler(users,
			new NotificationSender(provider, breakers), JsonMapper.builder().build());

	@Test
	void aPromotionSendsOneMessageToTheBuyer() {
		when(users.findById(buyerId)).thenReturn(Optional.of(new User(tenantId, "buyer1@example.com", UserRole.BUYER)));

		handler.handle(promotion(tenantId, buyerId));

		assertThat(provider.sentMessages()).hasSize(1);
		Notification sent = provider.sentMessages().get(0);
		assertThat(sent.recipient()).isEqualTo("buyer1@example.com");
		assertThat(sent.text()).contains(EXPIRES_AT);
	}

	@Test
	void otherEventTypesAreIgnored() {
		handler.handle(event(OutboxEventTypes.HOLD_EXPIRED, tenantId, payload(buyerId, EXPIRES_AT)));
		handler.handle(event(OutboxEventTypes.HOLD_CREATED, tenantId, payload(buyerId, EXPIRES_AT)));

		assertThat(provider.totalSent()).isZero();
		verifyNoInteractions(users);
	}

	@Test
	void anUnknownBuyerThrowsAndSendsNothing() {
		when(users.findById(buyerId)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> handler.handle(promotion(tenantId, buyerId)))
				.isInstanceOf(IllegalArgumentException.class);

		assertThat(provider.totalSent()).isZero();
	}

	@Test
	void aBuyerOfAnotherTenantIsTreatedAsUnknown() {
		UUID otherTenant = UUID.randomUUID();
		when(users.findById(buyerId)).thenReturn(Optional.of(new User(otherTenant, "buyer2@example.com", UserRole.BUYER)));

		assertThatThrownBy(() -> handler.handle(promotion(tenantId, buyerId)))
				.isInstanceOf(IllegalArgumentException.class);

		assertThat(provider.totalSent()).isZero();
	}

	@Test
	void anIncompleteEventThrows() {
		assertThatThrownBy(() -> handler.handle(event(OutboxEventTypes.WAITLIST_PROMOTED, tenantId,
				"{\"expires_at\":\"" + EXPIRES_AT + "\"}"))).isInstanceOf(IllegalArgumentException.class)
						.hasMessageContaining("buyer_id");
		assertThatThrownBy(() -> handler.handle(event(OutboxEventTypes.WAITLIST_PROMOTED, tenantId, payload(buyerId, null))))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("expires_at");
	}

	@Test
	void aProviderThatIsDownMakesTheHandlerThrowSoTheMessageIsTriedAgain() {
		when(users.findById(buyerId)).thenReturn(Optional.of(new User(tenantId, "buyer1@example.com", UserRole.BUYER)));
		provider.setDown(true);

		assertThatThrownBy(() -> handler.handle(promotion(tenantId, buyerId))).isInstanceOf(NotificationException.class);
	}

	@Test
	void anOpenBreakerMakesTheHandlerThrowToo() {
		when(users.findById(buyerId)).thenReturn(Optional.of(new User(tenantId, "buyer1@example.com", UserRole.BUYER)));
		provider.setDown(true);
		for (int i = 0; i < 20; i++) {
			assertThatThrownBy(() -> handler.handle(promotion(tenantId, buyerId))).isInstanceOf(NotificationException.class);
		}

		// The breaker is open now: the handler still throws, so the message is tried again later.
		provider.setDown(false);
		assertThatThrownBy(() -> handler.handle(promotion(tenantId, buyerId))).isInstanceOf(CircuitOpenException.class);
		assertThat(provider.totalSent()).isZero();
	}

	private static ReceivedEvent promotion(UUID tenantId, UUID buyerId) {
		return event(OutboxEventTypes.WAITLIST_PROMOTED, tenantId, payload(buyerId, EXPIRES_AT));
	}

	private static ReceivedEvent event(String type, UUID tenantId, String payload) {
		return new ReceivedEvent(type, UUID.randomUUID().toString(), tenantId.toString(), payload);
	}

	/** The ids and the time a real promotion event carries. A null time leaves it out. */
	private static String payload(UUID buyerId, String expiresAt) {
		String time = expiresAt == null ? "" : ",\"expires_at\":\"" + expiresAt + "\"";
		return "{\"entry_id\":\"" + UUID.randomUUID() + "\",\"event_id\":\"" + UUID.randomUUID()
				+ "\",\"buyer_id\":\"" + buyerId + "\",\"seat_id\":\"" + UUID.randomUUID() + "\",\"hold_id\":\""
				+ UUID.randomUUID() + "\"" + time + "}";
	}
}
