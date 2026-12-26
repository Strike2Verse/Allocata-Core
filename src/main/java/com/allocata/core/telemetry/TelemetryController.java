package com.allocata.core.telemetry;

import java.io.IOException;
import java.time.Duration;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * The live event stream (SSE) of the caller's tenant. Only admins can use it, see {@code SecurityConfig}. The
 * response stays open and gets one message for each event published on the {@link TelemetryBus}.
 */
@RestController
@Tag(name = "Telemetry")
public class TelemetryController {

	/** How long a connection stays open. Without a value the server would close it after about 30 seconds. */
	private static final Duration CONNECTION_TIME = Duration.ofMinutes(30);

	private final TelemetryBus bus;

	public TelemetryController(TelemetryBus bus) {
		this.bus = bus;
	}

	@Operation(summary = "Watch events as they happen",
			description = "Admins only. A Server-Sent Events stream of the events of the admin's tenant, with the "
					+ "type, id, time and correlation id of each. Events from before the connection are not sent.")
	@GetMapping(path = "/telemetry/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter events(CurrentUser user) throws IOException {
		SseEmitter emitter = new SseEmitter(CONNECTION_TIME.toMillis());
		// A comment line, which clients ignore. It sends the response headers now, not at the first event.
		emitter.send(SseEmitter.event().comment("connected"));

		TelemetryBus.Subscription subscription = bus.subscribe(user.tenantId(), event -> send(emitter, event));
		// However the connection ends, the listener is taken off the bus.
		emitter.onCompletion(subscription::close);
		emitter.onTimeout(subscription::close);
		emitter.onError(error -> subscription.close());
		return emitter;
	}

	private static void send(SseEmitter emitter, TelemetryEvent event) {
		try {
			emitter.send(SseEmitter.event().name(event.type()).data(event, MediaType.APPLICATION_JSON));
		}
		catch (IOException | IllegalStateException e) {
			// The client is gone. Ending the emitter removes the listener.
			emitter.completeWithError(e);
		}
	}
}
