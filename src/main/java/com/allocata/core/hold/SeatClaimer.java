package com.allocata.core.hold;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Calls the atomic Redis claim script from Java and translates its numeric reply into a
 * {@link SeatClaimResult}. No HTTP endpoint or database write happens here yet.
 */
@Component
public class SeatClaimer {

	private final StringRedisTemplate redis;
	private final DefaultRedisScript<Long> script;

	/** Loads the Lua script once at startup so claims do not re-read the file each time. */
	public SeatClaimer(StringRedisTemplate redis) {
		this.redis = redis;
		this.script = loadScript();
	}

	/**
	 * Attempts to claim one free seat for one buyer on an event. Both seat and buyer ids are
	 * checked before calling Redis so null values never reach the script.
	 */
	public SeatClaimResult claim(UUID tenantId, UUID eventId, UUID seatId, UUID buyerId) {
		Objects.requireNonNull(seatId, "seatId");
		Objects.requireNonNull(buyerId, "buyerId");
		String freeKey = FreeSeatKeys.forEvent(tenantId, eventId);
		String holdersKey = HoldKeys.forEvent(tenantId, eventId);
		Long code = redis.execute(script, List.of(freeKey, holdersKey), seatId.toString(), buyerId.toString());
		return toResult(code);
	}

	private static DefaultRedisScript<Long> loadScript() {
		DefaultRedisScript<Long> claimScript = new DefaultRedisScript<>();
		claimScript.setLocation(new ClassPathResource("scripts/claim_seat.lua"));
		claimScript.setResultType(Long.class);
		return claimScript;
	}

	private static SeatClaimResult toResult(Long code) {
		if (code == null) {
			throw new IllegalStateException("claim_seat.lua returned null");
		}
		if (code == 1L) {
			return SeatClaimResult.CLAIMED;
		}
		if (code == -1L) {
			return SeatClaimResult.SEAT_NOT_FREE;
		}
		if (code == -2L) {
			return SeatClaimResult.ALREADY_HOLDING;
		}
		throw new IllegalStateException("Unexpected claim_seat.lua return code: " + code);
	}
}
