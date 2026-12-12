package com.allocata.core.event;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.security.CurrentUser;
import com.allocata.core.user.UserRole;

/**
 * Creating and reading events. Everything is limited to the caller's tenant, and only admins
 * can see DRAFT events.
 */
@Service
public class EventService {

	private final EventRepository events;

	public EventService(EventRepository events) {
		this.events = events;
	}

	public EventResponse create(CurrentUser user, CreateEventRequest request) {
		Event event = new Event(user.tenantId(), request.name(), request.venue(), request.startsAt());
		return EventResponse.from(events.save(event));
	}

	/** The soonest event comes first. */
	public List<EventResponse> list(CurrentUser user) {
		List<Event> found = user.role() == UserRole.ADMIN
				? events.findByTenantIdOrderByStartsAt(user.tenantId())
				: events.findByTenantIdAndStatusNotOrderByStartsAt(user.tenantId(), EventStatus.DRAFT);
		return found.stream().map(EventResponse::from).toList();
	}

	/**
	 * An event the caller may not see gives the same NOT_FOUND as one that does not exist, so
	 * the answer does not reveal drafts or another tenant's events.
	 */
	public EventResponse get(CurrentUser user, UUID eventId) {
		return events.findByIdAndTenantId(eventId, user.tenantId())
				.filter(event -> user.role() == UserRole.ADMIN || event.getStatus() != EventStatus.DRAFT)
				.map(EventResponse::from)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Event not found"));
	}
}
