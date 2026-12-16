package com.allocata.core.idempotency;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.security.CurrentUser;

/**
 * Stops the same action from running twice at once. While an action runs, its key is marked
 * in Redis. The answer is not saved yet, so a repeat sent afterwards runs again.
 */
@Component
public class Idempotency {

	/** If the app dies mid-request, the mark disappears by itself after this time. */
	private static final Duration IN_PROGRESS_TIME = Duration.ofSeconds(60);

	private static final Logger log = LoggerFactory.getLogger(Idempotency.class);

	private final StringRedisTemplate redis;

	public Idempotency(StringRedisTemplate redis) {
		this.redis = redis;
	}

	/** Each user has their own keys, so two users who pick the same value do not collide. */
	public static String redisKey(UUID tenantId, UUID userId, String key) {
		return "allocata:tenant:" + tenantId + ":user:" + userId + ":idempotency:" + key;
	}

	/** Runs the action, unless this user's key is already in use by a running request. */
	public <T> T once(CurrentUser user, String key, Supplier<T> action) {
		IdempotencyKey.check(key);
		String name = redisKey(user.tenantId(), user.userId(), key);

		// One command checks and writes, so two requests cannot both find the key free.
		Boolean marked = redis.opsForValue().setIfAbsent(name, "IN_PROGRESS", IN_PROGRESS_TIME);
		if (!Boolean.TRUE.equals(marked)) {
			throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS);
		}

		try {
			return action.get();
		}
		finally {
			clear(name);
		}
	}

	/** A failure here must not turn a finished action into an error. The mark expires anyway. */
	private void clear(String name) {
		try {
			redis.delete(name);
		}
		catch (RuntimeException e) {
			log.warn("Could not clear an idempotency mark, it expires by itself", e);
		}
	}
}
