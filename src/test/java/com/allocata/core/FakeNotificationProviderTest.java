package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.allocata.core.notification.FakeNotificationProvider;
import com.allocata.core.notification.Notification;
import com.allocata.core.notification.NotificationException;

/** The fake provider: it records what it is given, it can be switched to down, and it stays small. */
class FakeNotificationProviderTest {

	private final FakeNotificationProvider provider = new FakeNotificationProvider();

	@Test
	void aSentMessageIsRecorded() {
		Notification message = new Notification("buyer1@example.com", "A seat is held for you", "Check out soon.");

		provider.send(message);

		assertThat(provider.sentMessages()).containsExactly(message);
		assertThat(provider.totalSent()).isEqualTo(1);
	}

	@Test
	void aProviderSetToDownThrowsAndRecordsNothingUntilItWorksAgain() {
		provider.setDown(true);

		assertThatThrownBy(() -> provider.send(message(1))).isInstanceOf(NotificationException.class);
		assertThat(provider.sentMessages()).isEmpty();
		assertThat(provider.totalSent()).isZero();
		assertThat(provider.failedSends()).isEqualTo(1);

		provider.setDown(false);
		provider.send(message(2));
		assertThat(provider.sentMessages()).containsExactly(message(2));
	}

	@Test
	void onlyTheLastHundredMessagesAreKept() {
		for (int i = 1; i <= 150; i++) {
			provider.send(message(i));
		}

		assertThat(provider.sentMessages()).hasSize(FakeNotificationProvider.KEEP_LAST);
		// The oldest 50 were forgotten. The first one kept is number 51 and the last is number 150.
		assertThat(provider.sentMessages().get(0)).isEqualTo(message(51));
		assertThat(provider.sentMessages().get(99)).isEqualTo(message(150));
		// The total still counts every message.
		assertThat(provider.totalSent()).isEqualTo(150);
	}

	@Test
	void resetForgetsEverythingAndMakesTheProviderWorkAgain() {
		provider.send(message(1));
		provider.setDown(true);

		provider.reset();

		assertThat(provider.sentMessages()).isEmpty();
		assertThat(provider.totalSent()).isZero();
		provider.send(message(2));
		assertThat(provider.totalSent()).isEqualTo(1);
	}

	@Test
	void aNotificationDoesNotShowItsContentsWhenItIsPrinted() {
		Notification message = new Notification("buyer1@example.com", "A seat is held for you", "Check out soon.");

		assertThat(message.toString()).doesNotContain("buyer1@example.com").doesNotContain("Check out soon.");
	}

	private static Notification message(int number) {
		return new Notification("buyer" + number + "@example.com", "Subject " + number, "Text " + number);
	}
}
