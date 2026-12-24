package com.allocata.core.notification;

import org.springframework.stereotype.Component;

import com.allocata.core.breaker.CircuitBreaker;
import com.allocata.core.breaker.CircuitBreakerFactory;
import com.allocata.core.breaker.CircuitOpenException;

/**
 * Sends a message through the provider, behind the circuit breaker named "notification". When the
 * provider keeps failing, the breaker opens and the next sends fail at once, without calling the
 * provider, until the cooldown is over and a test send works.
 *
 * <p>The sender does not catch anything. A failed send reaches the caller as a
 * {@link NotificationException}, and a refused one as a {@link CircuitOpenException}. The caller
 * decides what to do; the event handler of the next step lets the error go on, so the message is
 * tried again later.
 */
@Component
public class NotificationSender {

	/** All senders in the app share the one breaker with this name, so they share what it learns. */
	public static final String BREAKER_NAME = "notification";

	private final NotificationProvider provider;
	private final CircuitBreaker breaker;

	public NotificationSender(NotificationProvider provider, CircuitBreakerFactory breakers) {
		this.provider = provider;
		this.breaker = breakers.named(BREAKER_NAME);
	}

	/**
	 * @throws NotificationException if the provider could not take the message
	 * @throws CircuitOpenException  if the breaker is open, so the provider was not called
	 */
	public void send(Notification notification) {
		breaker.call(() -> {
			provider.send(notification);
			return null;
		});
	}
}
