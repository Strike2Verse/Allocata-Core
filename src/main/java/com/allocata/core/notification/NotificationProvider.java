package com.allocata.core.notification;

/**
 * The service that really delivers a message, such as an email or SMS company. Only a fake one
 * exists in this project, so nothing leaves the machine. Calls to a provider can fail, so they go
 * through a circuit breaker.
 */
public interface NotificationProvider {

	/**
	 * Delivers the message.
	 *
	 * @throws NotificationException if the provider could not take the message
	 */
	void send(Notification notification);
}
