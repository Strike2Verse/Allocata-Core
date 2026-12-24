package com.allocata.core.notification;

/** The provider could not take a message. The circuit breaker counts it as a failed call. */
public class NotificationException extends RuntimeException {

	public NotificationException(String message) {
		super(message);
	}
}
