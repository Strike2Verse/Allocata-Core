package com.allocata.core.ratelimit;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Counts requests per caller in a sliding window, with a Redis script so that many requests at
 * the same moment cannot all slip under the limit. The window slides: it always covers the last
 * stretch of time, so there is no moment when the count suddenly resets.
 */
@Component
public class RateLimiter {

	private final StringRedisTemplate redis;
	private final DefaultRedisScript<Long> script;

	public RateLimiter(StringRedisTemplate redis) {
		this.redis = redis;
		this.script = new DefaultRedisScript<>();
		this.script.setLocation(new ClassPathResource("scripts/rate_limit.lua"));
		this.script.setResultType(Long.class);
	}

	/**
	 * Counts one request, unless the caller is already at the limit. A refused request is not
	 * counted, so waiting is enough to be let in again.
	 *
	 * @param key who is counted, for example one IP address; each key has its own count
	 * @param limit the most requests allowed in the window
	 * @param window how far back requests are counted
	 */
	public RateLimitDecision check(String key, int limit, Duration window) {
		Objects.requireNonNull(key, "key");
		if (limit <= 0 || window.isZero() || window.isNegative()) {
			throw new IllegalArgumentException("The limit and the window must be greater than zero");
		}
		Long wait = redis.execute(script, List.of(key), Integer.toString(limit), Long.toString(window.toMillis()),
				UUID.randomUUID().toString());
		if (wait == null) {
			throw new IllegalStateException("rate_limit.lua returned null");
		}
		return wait == 0L ? RateLimitDecision.allow() : RateLimitDecision.refuse(Duration.ofMillis(wait));
	}
}
