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

import tools.jackson.databind.json.JsonMapper;

/**
 * Runs an action once per key. While it runs, the key is marked in Redis. When it finishes, the
 * answer is saved there, and a repeat gets that answer without running the action again.
 */
@Component
public class Idempotency {

	/** If the app dies mid-request, the mark disappears by itself after this time. */
	private static final Duration IN_PROGRESS_TIME = Duration.ofSeconds(60);

	private static final Duration ANSWER_TIME = Duration.ofHours(24);

	private static final Logger log = LoggerFactory.getLogger(Idempotency.class);

	private final StringRedisTemplate redis;
	private final JsonMapper json;

	public Idempotency(StringRedisTemplate redis, JsonMapper json) {
		this.redis = redis;
		this.json = json;
	}

	/**
	 * What Redis keeps under a key. With no response and no error, the request is still running.
	 *
	 * @param request what was asked for, to notice a key reused for something else
	 * @param response the successful answer as JSON
	 * @param error the error code, if the answer was an error
	 * @param message the error message
	 */
	private record Entry(String request, String response, ErrorCode error, String message) {
	}

	/** Each user has their own keys, so two users who pick the same value do not collide. */
	public static String redisKey(UUID tenantId, UUID userId, String key) {
		return "allocata:tenant:" + tenantId + ":user:" + userId + ":idempotency:" + key;
	}

	/**
	 * Runs the action for a new key. For a key seen before, it returns or throws the saved answer.
	 * Server errors are not saved, so a retry can try again.
	 *
	 * @param request describes what is asked for; the same key must always come with the same text
	 */
	public <T> T once(CurrentUser user, String key, String request, Class<T> type, Supplier<T> action) {
		IdempotencyKey.check(key);
		String name = redisKey(user.tenantId(), user.userId(), key);

		// One command checks and writes, so two requests cannot both find the key free.
		String mark = json.writeValueAsString(new Entry(request, null, null, null));
		if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(name, mark, IN_PROGRESS_TIME))) {
			return earlierAnswer(name, request, type);
		}

		T result;
		try {
			result = action.get();
		}
		catch (ApiException e) {
			if (e.code().status().is5xxServerError()) {
				clear(name);
			}
			else {
				save(name, new Entry(request, null, e.code(), e.getMessage()));
			}
			throw e;
		}
		catch (RuntimeException e) {
			clear(name);
			throw e;
		}
		save(name, new Entry(request, json.writeValueAsString(result), null, null));
		return result;
	}

	private <T> T earlierAnswer(String name, String request, Class<T> type) {
		String stored = redis.opsForValue().get(name);
		if (stored == null) {
			// It vanished just now, so the client can simply try again.
			throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS);
		}
		Entry entry = json.readValue(stored, Entry.class);
		if (!entry.request().equals(request)) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED,
					IdempotencyKey.HEADER + " was already used for a different request");
		}
		if (entry.error() != null) {
			throw new ApiException(entry.error(), entry.message());
		}
		if (entry.response() == null) {
			throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS);
		}
		return json.readValue(entry.response(), type);
	}

	/** A failure here must not turn a finished action into an error. The mark expires anyway. */
	private void save(String name, Entry entry) {
		try {
			redis.opsForValue().set(name, json.writeValueAsString(entry), ANSWER_TIME);
		}
		catch (RuntimeException e) {
			log.warn("Could not save an idempotent answer, the mark expires by itself", e);
		}
	}

	private void clear(String name) {
		try {
			redis.delete(name);
		}
		catch (RuntimeException e) {
			log.warn("Could not clear an idempotency mark, it expires by itself", e);
		}
	}
}
