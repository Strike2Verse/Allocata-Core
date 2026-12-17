package com.allocata.core.hold;

import java.util.UUID;

/** What Redis needs to know about a hold that just expired. */
public record ExpiredHold(UUID tenantId, UUID eventId, UUID seatId, UUID buyerId) {
}
