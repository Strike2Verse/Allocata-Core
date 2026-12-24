package com.allocata.core.notification;

import java.util.Objects;

/**
 * One message for one person: who gets it, a subject and the text.
 *
 * <p>The recipient and the text are personal data. {@link #toString()} hides them, so a notification
 * that is logged by mistake does not leak them.
 */
public record Notification(String recipient, String subject, String text) {

	public Notification {
		Objects.requireNonNull(recipient, "recipient");
		Objects.requireNonNull(subject, "subject");
		Objects.requireNonNull(text, "text");
	}

	@Override
	public String toString() {
		return "Notification[contents hidden]";
	}
}
