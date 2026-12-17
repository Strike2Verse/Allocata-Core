package com.allocata.core.hold;

import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Offers seats in Redis while the app runs. It only ever adds, so it cannot remove a seat or
 * a buyer that a claim put there. {@link FreeSeatLoader} does the full rebuild at startup.
 */
@Component
public class FreeSeats {

	private final StringRedisTemplate redis;

	public FreeSeats(StringRedisTemplate redis) {
		this.redis = redis;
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
