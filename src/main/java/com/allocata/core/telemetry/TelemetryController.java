package com.allocata.core.telemetry;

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

	private final TelemetryConnections connections;

	public TelemetryController(TelemetryConnections connections) {
		this.connections = connections;
	}

	@Operation(summary = "Watch events as they happen",
			description = "Admins only. A Server-Sent Events stream of the events of the admin's tenant, with the "
					+ "type, id, time and correlation id of each. Events from before the connection are not sent. "
					+ "Answers 429 when too many streams are open.")
	@GetMapping(path = "/telemetry/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter events(CurrentUser user) {
		return connections.open(user.tenantId());
	}
}
