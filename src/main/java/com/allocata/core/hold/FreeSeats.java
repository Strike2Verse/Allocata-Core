package com.allocata.core.hold;

import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Changes what Redis offers while the app runs. Offering a seat only adds, so it cannot remove
 * a seat or a buyer that a claim put there. {@link FreeSeatLoader} does the full rebuild at startup.
 */
@Component
public class FreeSeats {

	private final StringRedisTemplate redis;

	public FreeSeats(StringRedisTemplate redis) {
		this.redis = redis;
	}

	/** Stops offering an event: both of its sets are removed. Removing what is not there changes nothing. */
	public void withdraw(UUID tenantId, UUID eventId) {
		redis.delete(List.of(FreeSeatKeys.forEvent(tenantId, eventId), HoldKeys.forEvent(tenantId, eventId)));
	}

	/** Adding a seat that is already there changes nothing. */
	public void offer(UUID tenantId, UUID eventId, List<UUID> seatIds) {
		if (seatIds.isEmpty()) {
			return;
		}
		redis.opsForSet().add(FreeSeatKeys.forEvent(tenantId, eventId),
				seatIds.stream().map(UUID::toString).toArray(String[]::new));
	}
}
