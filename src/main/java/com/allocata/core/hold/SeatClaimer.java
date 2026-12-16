package com.allocata.core.hold;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Calls the atomic Redis scripts that claim a seat and release a claim, and translates their
 * numeric replies. The database is written by {@link HoldService}, not here.
 */
@Component
public class SeatClaimer {

	private final StringRedisTemplate redis;
	private final DefaultRedisScript<Long> claimScript;
	private final DefaultRedisScript<Long> releaseScript;

	/** Loads the Lua scripts once at startup so calls do not re-read the files each time. */
	public SeatClaimer(StringRedisTemplate redis) {
		this.redis = redis;
		this.claimScript = loadScript("scripts/claim_seat.lua");
		this.releaseScript = loadScript("scripts/release_seat.lua");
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
		Long code = redis.execute(claimScript, List.of(freeKey, holdersKey), seatId.toString(), buyerId.toString());
		return toResult(code);
	}

	/**
	 * Undoes a claim: the seat goes back to the free set and the buyer leaves the holders. Call it
	 * only for a seat this buyer just claimed, because Redis does not record which seat a buyer holds.
	 *
	 * @return false if the buyer held nothing, in which case nothing changed
	 */
	public boolean release(UUID tenantId, UUID eventId, UUID seatId, UUID buyerId) {
		Objects.requireNonNull(seatId, "seatId");
		Objects.requireNonNull(buyerId, "buyerId");
		String freeKey = FreeSeatKeys.forEvent(tenantId, eventId);
		String holdersKey = HoldKeys.forEvent(tenantId, eventId);
		Long code = redis.execute(releaseScript, List.of(freeKey, holdersKey), seatId.toString(), buyerId.toString());
		if (code == null) {
			throw new IllegalStateException("release_seat.lua returned null");
		}
		return code == 1L;
	}

	/**
	 * Removes the buyer from the holders but leaves the seat out of the free set. For a claim the
	 * database refused because the seat is already taken, so Redis stops offering it.
	 */
	public void forgetHolder(UUID tenantId, UUID eventId, UUID buyerId) {
		Objects.requireNonNull(buyerId, "buyerId");
		redis.opsForSet().remove(HoldKeys.forEvent(tenantId, eventId), buyerId.toString());
	}

	private static DefaultRedisScript<Long> loadScript(String path) {
		DefaultRedisScript<Long> script = new DefaultRedisScript<>();
		script.setLocation(new ClassPathResource(path));
		script.setResultType(Long.class);
		return script;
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
