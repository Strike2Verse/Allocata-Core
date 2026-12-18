package com.allocata.core.ratelimit;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Counts every request by the IP address it came from and refuses it once the address is over its
 * limit. It runs before the login check, so a flood is stopped before the app spends time on
 * tokens or passwords. Login attempts also have a lower limit of their own.
 *
 * <p>The address is the one of the connection. Headers such as {@code X-Forwarded-For} are not
 * used, because any caller can fake them. Behind a proxy this needs a change at deployment.
 *
 * <p>If Redis cannot be reached, requests go through and the failure is logged. Refusing everyone
 * because the counter is down would be worse than not limiting for a while.
 *
 * <p>It is registered by {@link RateLimitConfig}, not found by scanning, so the small tests that
 * start only the web layer do not pick it up and need no Redis.
 */
public class RateLimitFilter extends OncePerRequestFilter {

	private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

	/** During a Redis outage every request fails to count, so the log gets one line per this long. */
	private static final long LOG_EVERY_MILLIS = 30_000;

	private static final String LOGIN_PATH = "/auth/login";

	/** The health check is used by Docker and load balancers, so it is never counted or refused. */
	private static final String HEALTH_PATH = "/actuator/health";

	private final RateLimiter limiter;
	private final RateLimitProperties properties;
	private final ObjectProvider<HandlerExceptionResolver> errors;
	private final AtomicLong lastLogged = new AtomicLong();

	RateLimitFilter(RateLimiter limiter, RateLimitProperties properties,
			ObjectProvider<HandlerExceptionResolver> errors) {
		this.limiter = limiter;
		this.properties = properties;
		this.errors = errors;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return request.getRequestURI().startsWith(HEALTH_PATH);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		RateLimitDecision decision = decide(request);
		if (!decision.allowed()) {
			// Round up, so a caller who waits this long is really let in.
			long seconds = Math.max(1, (decision.retryAfter().toMillis() + 999) / 1000);
			response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(seconds));
			// The global exception handler writes the usual error format.
			errors.getObject().resolveException(request, response, null, new ApiException(ErrorCode.RATE_LIMITED));
			return;
		}
		chain.doFilter(request, response);
	}

	/** Counts the request. If the counter cannot be reached, the request is allowed. */
	private RateLimitDecision decide(HttpServletRequest request) {
		String address = request.getRemoteAddr();
		Duration window = properties.getWindow();
		try {
			RateLimitDecision decision = limiter.check("allocata:ratelimit:ip:" + address, properties.getRequests(),
					window);
			if (decision.allowed() && isLogin(request)) {
				decision = limiter.check("allocata:ratelimit:login:" + address, properties.getLoginRequests(),
						window);
			}
			return decision;
		}
		catch (RuntimeException e) {
			logOccasionally(e);
			return RateLimitDecision.allow();
		}
	}

	private void logOccasionally(RuntimeException e) {
		long now = System.currentTimeMillis();
		long before = lastLogged.get();
		if (now - before >= LOG_EVERY_MILLIS && lastLogged.compareAndSet(before, now)) {
			log.warn("The rate limit counter is not available, so requests are not limited", e);
		}
	}

	private static boolean isLogin(HttpServletRequest request) {
		return "POST".equals(request.getMethod()) && LOGIN_PATH.equals(request.getRequestURI());
	}
}
