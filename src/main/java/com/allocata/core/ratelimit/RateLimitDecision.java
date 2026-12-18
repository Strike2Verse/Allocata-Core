package com.allocata.core.ratelimit;

import java.time.Duration;

/**
 * The answer of the rate limiter for one request.
 *
 * @param allowed false when the caller has used up the limit
 * @param retryAfter how long to wait before a request would be allowed; zero when allowed
 */
public record RateLimitDecision(boolean allowed, Duration retryAfter) {

	static RateLimitDecision allow() {
		return new RateLimitDecision(true, Duration.ZERO);
	}

	static RateLimitDecision refuse(Duration retryAfter) {
		return new RateLimitDecision(false, retryAfter);
	}
}
