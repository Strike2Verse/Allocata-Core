package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.allocata.core.telemetry.TelemetryBus;
import com.allocata.core.telemetry.TelemetryEvent;

/** Checks the in-memory event bus on its own, with no Spring and no containers. All data is fake. */
class TelemetryBusTest {

	private final TelemetryBus bus = new TelemetryBus();

	@Test
	void aListenerGetsOnlyTheEventsOfItsOwnTenant() {
		UUID first = UUID.randomUUID();
		UUID second = UUID.randomUUID();
		List<TelemetryEvent> ofFirst = new ArrayList<>();
		List<TelemetryEvent> ofSecond = new ArrayList<>();
		bus.subscribe(first, ofFirst::add);
		bus.subscribe(second, ofSecond::add);
		TelemetryEvent event = newEvent();

		bus.publish(first, event);

		assertThat(ofFirst).containsExactly(event);
		assertThat(ofSecond).isEmpty();
	}

	@Test
	void everyListenerOfATenantGetsTheEvent() {
		UUID tenant = UUID.randomUUID();
		List<TelemetryEvent> one = new ArrayList<>();
		List<TelemetryEvent> two = new ArrayList<>();
		bus.subscribe(tenant, one::add);
		bus.subscribe(tenant, two::add);
		TelemetryEvent event = newEvent();

		bus.publish(tenant, event);

		assertThat(one).containsExactly(event);
		assertThat(two).containsExactly(event);
	}

	@Test
	void aRemovedListenerGetsNothingAndTheOthersStillDo() {
		UUID tenant = UUID.randomUUID();
		List<TelemetryEvent> removed = new ArrayList<>();
		List<TelemetryEvent> kept = new ArrayList<>();
		TelemetryBus.Subscription subscription = bus.subscribe(tenant, removed::add);
		bus.subscribe(tenant, kept::add);

		subscription.close();
		// Closing twice must not remove anyone else.
		subscription.close();
		bus.publish(tenant, newEvent());

		assertThat(removed).isEmpty();
		assertThat(kept).hasSize(1);
	}

	@Test
	void aListenerThatFailsDoesNotStopTheOthers() {
		UUID tenant = UUID.randomUUID();
		List<TelemetryEvent> received = new ArrayList<>();
		bus.subscribe(tenant, event -> {
			throw new IllegalStateException("this listener is broken");
		});
		bus.subscribe(tenant, received::add);

		bus.publish(tenant, newEvent());

		assertThat(received).hasSize(1);
	}

	@Test
	void anEventWithNoListenerIsDroppedAndNotKeptForLater() {
		UUID tenant = UUID.randomUUID();
		bus.publish(tenant, newEvent());
		List<TelemetryEvent> late = new ArrayList<>();

		bus.subscribe(tenant, late::add);

		assertThat(late).isEmpty();
	}

	private static TelemetryEvent newEvent() {
		return new TelemetryEvent("HOLD_CREATED", UUID.randomUUID().toString(), Instant.now(), "fake-correlation-1");
	}
}
