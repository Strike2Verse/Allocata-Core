package com.allocata.core.event;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import com.allocata.core.state.StatusRules;

/** A show or match that sells seats. Maps to the events table. */
@Entity
@Table(name = "events")
public class Event {

	@Id
	@GeneratedValue
	private UUID id;

	@Column(nullable = false)
	private UUID tenantId;

	@Column(nullable = false, columnDefinition = "text")
	private String name;

	@Column(nullable = false, columnDefinition = "text")
	private String venue;

	/**
	 * The new name of the venue column. While the rename is going on, both are written and {@link #venue} is read.
	 */
	@Column(columnDefinition = "text")
	private String venueName;

	@Column(nullable = false, columnDefinition = "timestamptz")
	private Instant startsAt;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, columnDefinition = "text")
	private EventStatus status;

	/** Optimistic locking: an update made from an old copy of the event is refused. */
	@Version
	@Column(nullable = false)
	private int version;

	@Column(nullable = false, updatable = false, columnDefinition = "timestamptz")
	private Instant createdAt;

	/** For JPA only. */
	protected Event() {
	}

	/** A new event starts as DRAFT, like the database default. */
	public Event(UUID tenantId, String name, String venue, Instant startsAt) {
		this.tenantId = tenantId;
		this.name = name;
		this.venue = venue;
		this.venueName = venue;
		this.startsAt = startsAt;
		this.status = EventStatus.DRAFT;
		this.createdAt = Instant.now();
	}

	/** Opens the sale of a draft event. */
	public void putOnSale() {
		this.status = StatusRules.change(status, EventStatus.ON_SALE);
	}

	/** Ends the sale. A closed event cannot be opened again. */
	public void close() {
		this.status = StatusRules.change(status, EventStatus.CLOSED);
	}

	public UUID getId() {
		return id;
	}

	public UUID getTenantId() {
		return tenantId;
	}

	public String getName() {
		return name;
	}

	public String getVenue() {
		return venue;
	}

	public Instant getStartsAt() {
		return startsAt;
	}

	public EventStatus getStatus() {
		return status;
	}

	public int getVersion() {
		return version;
	}

	public Instant getCreatedAt() {
		return createdAt;
	}
}
