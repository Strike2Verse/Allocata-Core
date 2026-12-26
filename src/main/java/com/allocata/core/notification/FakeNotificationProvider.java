package com.allocata.core.notification;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.allocata.core.chaos.FaultStore;
import com.allocata.core.chaos.FaultType;

/**
 * A provider that sends nothing. It keeps the last {@value #KEEP_LAST} messages in memory so tests
 * can see what would have been sent, and it can be switched to "down" to make every send fail. It
 * is the only provider in the project: no real email or SMS service is ever called. Sends also fail while the
 * {@code FAIL_NOTIFICATIONS} fault is on.
 *
 * <p>Many threads can use it at once.
 */
@Component
public class FakeNotificationProvider implements NotificationProvider {

	/** How many messages are kept. Older ones are forgotten, so a long running app stays small. */
	public static final int KEEP_LAST = 100;

	private final Deque<Notification> sent = new ArrayDeque<>();
	private long totalSent;
	private long failedSends;
	private boolean down;
	/** Null when the provider is made by hand, without faults. */
	private final FaultStore faults;

	public FakeNotificationProvider() {
		this.faults = null;
	}

	@Autowired
	public FakeNotificationProvider(FaultStore faults) {
		this.faults = faults;
	}

	@Override
	public synchronized void send(Notification notification) {
		if (down || (faults != null && faults.isOn(FaultType.FAIL_NOTIFICATIONS))) {
			failedSends++;
			throw new NotificationException("The notification provider is down");
		}
		if (sent.size() == KEEP_LAST) {
			sent.removeFirst();
		}
		sent.addLast(notification);
		totalSent++;
	}

	/** Makes every send fail (true) or work again (false). */
	public synchronized void setDown(boolean down) {
		this.down = down;
	}

	/** The kept messages, the oldest first. */
	public synchronized List<Notification> sentMessages() {
		return List.copyOf(sent);
	}

	/** How many messages were sent since the start, including those that are no longer kept. */
	public synchronized long totalSent() {
		return totalSent;
	}

	/** How many sends were refused because the provider was down. Tests use it to see the retries. */
	public synchronized long failedSends() {
		return failedSends;
	}

	/** Forgets all messages and makes the provider work again. Tests use it to start clean. */
	public synchronized void reset() {
		sent.clear();
		totalSent = 0;
		failedSends = 0;
		down = false;
	}
}
