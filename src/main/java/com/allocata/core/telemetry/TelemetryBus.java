package com.allocata.core.telemetry;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Passes live events to whoever is listening now, separately for each tenant, so a listener never gets the events of
 * another tenant. Everything is in memory: nothing is saved, and an event published while nobody listens is dropped.
 *
 * <p>Listeners are called one after another on the thread that publishes, so a listener must not be slow. One that
 * throws is logged and does not stop the others. Safe to use from several threads.
 */
@Component
public class TelemetryBus {

	private static final Logger log = LoggerFactory.getLogger(TelemetryBus.class);

	private final Map<UUID, List<Consumer<TelemetryEvent>>> listeners = new ConcurrentHashMap<>();

	/** Adds a listener for the events of one tenant. Close the result to remove it again. */
	public Subscription subscribe(UUID tenantId, Consumer<TelemetryEvent> listener) {
		Objects.requireNonNull(tenantId, "tenantId");
		Objects.requireNonNull(listener, "listener");
		// compute changes the list of one tenant in one step, so a subscribe and a removal cannot lose each other.
		listeners.compute(tenantId, (id, list) -> {
			List<Consumer<TelemetryEvent>> updated = list == null ? new CopyOnWriteArrayList<>() : list;
			updated.add(listener);
			return updated;
		});
		return () -> remove(tenantId, listener);
	}

	/** Gives the event to every listener of the tenant. */
	public void publish(UUID tenantId, TelemetryEvent event) {
		for (Consumer<TelemetryEvent> listener : listeners.getOrDefault(tenantId, List.of())) {
			try {
				listener.accept(event);
			}
			catch (RuntimeException e) {
				log.warn("A listener could not take event {} id={}", event.type(), event.eventId(), e);
			}
		}
	}

	/** Takes the listener out, and the tenant's entry too when it was the last one. */
	private void remove(UUID tenantId, Consumer<TelemetryEvent> listener) {
		listeners.computeIfPresent(tenantId, (id, list) -> {
			list.remove(listener);
			return list.isEmpty() ? null : list;
		});
	}

	/** One listener on the bus. Closing it removes the listener; closing it again does nothing. */
	public interface Subscription extends AutoCloseable {

		@Override
		void close();
	}
}
