package com.allocata.core.hold;

import java.util.UUID;

/** What Redis needs to know about a hold that just ended, by expiring or by being released. */
public record EndedHold(UUID tenantId, UUID eventId, UUID seatId, UUID buyerId) {
}
