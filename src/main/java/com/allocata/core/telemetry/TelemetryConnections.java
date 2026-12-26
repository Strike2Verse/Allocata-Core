package com.allocata.core.telemetry;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;

/**
 * The event streams that are open on this instance. It opens them, refuses one too many, sends a heartbeat and
 * forgets a stream when it ends.
 *
 * <p>A client that vanished, for example a laptop that went to sleep, is only noticed when something is sent to
 * it and fails. Events may be rare, so a comment line is sent on every stream every few seconds, which clients
 * ignore.
 */
@Component
public class TelemetryConnections {

	private final TelemetryBus bus;
	private final int maxConnections;
	private final Duration connectionTime;

	/** Each open stream, with its place on the bus. */
	private final Map<SseEmitter, TelemetryBus.Subscription> open = new ConcurrentHashMap<>();

	public TelemetryConnections(TelemetryBus bus,
			@Value("${allocata.telemetry.max-connections:100}") int maxConnections,
			@Value("${allocata.telemetry.connection-time:30m}") Duration connectionTime) {
		if (maxConnections < 1 || !connectionTime.isPositive()) {
			throw new IllegalStateException(
					"allocata.telemetry.max-connections and connection-time must be more than 0");
		}
		this.bus = bus;
		this.maxConnections = maxConnections;
		this.connectionTime = connectionTime;
	}

	/**
	 * Opens a stream of the tenant's events.
	 *
	 * @throws ApiException with {@code RATE_LIMITED} if the most streams allowed are open already
	 */
	// synchronized, so two requests cannot both take the last free place.
	public synchronized SseEmitter open(UUID tenantId) {
		if (open.size() >= maxConnections) {
			throw new ApiException(ErrorCode.RATE_LIMITED, "Too many open event streams, try again later");
		}
		SseEmitter emitter = new SseEmitter(connectionTime.toMillis());
		// A comment line. It sends the response headers now, not at the first event.
		send(emitter, SseEmitter.event().comment("connected"));
		open.put(emitter, bus.subscribe(tenantId, event -> send(emitter,
				SseEmitter.event().name(event.type()).data(event, MediaType.APPLICATION_JSON))));

		// However the stream ends, it is forgotten.
		emitter.onCompletion(() -> forget(emitter));
		emitter.onError(error -> forget(emitter));
		// Ending it here is the normal end of a stream. Without this, the timeout would be logged as an error.
		emitter.onTimeout(emitter::complete);
		return emitter;
	}

	/** Sends a comment on every stream. One that cannot take it is forgotten. */
	@Scheduled(fixedDelayString = "${allocata.telemetry.heartbeat:15s}")
	public void heartbeat() {
		open.keySet().forEach(emitter -> send(emitter, SseEmitter.event().comment("heartbeat")));
	}

	/** How many streams are open now. */
	public int count() {
		return open.size();
	}

	private void send(SseEmitter emitter, SseEmitter.SseEventBuilder message) {
		try {
			emitter.send(message);
		}
		catch (IOException | IllegalStateException e) {
			// The client is gone.
			forget(emitter);
			emitter.completeWithError(e);
		}
	}

	private void forget(SseEmitter emitter) {
		TelemetryBus.Subscription subscription = open.remove(emitter);
		if (subscription != null) {
			subscription.close();
		}
	}
}
