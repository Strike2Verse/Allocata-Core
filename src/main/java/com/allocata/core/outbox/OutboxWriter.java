package com.allocata.core.outbox;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

/**
 * Saves an event in the outbox. It must run inside a transaction that is already open, the one
 * that saves the change the event describes, so both are saved or neither. Called outside a
 * transaction it refuses, so it cannot be used by accident in a way that loses that guarantee.
 * Later a relay reads the PENDING rows and sends them.
 *
 * <p>Put ids and times in the payload, never names, emails or other personal data.
 */
@Service
public class OutboxWriter {

	private final OutboxEventRepository events;
	private final JsonMapper json;

	public OutboxWriter(OutboxEventRepository events, JsonMapper json) {
		this.events = events;
		this.json = json;
	}

	/**
	 * @param tenantId    the tenant the event belongs to
	 * @param eventType   one of {@link OutboxEventTypes}
	 * @param aggregateId the id of the hold, order or other row the event is about
	 * @param payload     the details, written as JSON
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public OutboxEvent add(UUID tenantId, String eventType, UUID aggregateId, Map<String, ?> payload) {
		return events.save(new OutboxEvent(tenantId, eventType, aggregateId, json.writeValueAsString(payload)));
	}
}
