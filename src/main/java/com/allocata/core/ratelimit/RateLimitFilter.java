package com.allocata.core.ratelimit;

import java.io.IOException;
import java.time.Duration;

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
 * <p>It is registered by {@link RateLimitConfig}, not found by scanning, so the small tests that
 * start only the web layer do not pick it up and need no Redis.
 */
public class RateLimitFilter extends OncePerRequestFilter {

	private static final String LOGIN_PATH = "/auth/login";

	/** The health check is used by Docker and load balancers, so it is never counted or refused. */
	private static final String HEALTH_PATH = "/actuator/health";

	private final RateLimiter limiter;
	private final RateLimitProperties properties;
	private final ObjectProvider<HandlerExceptionResolver> errors;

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
		String address = request.getRemoteAddr();
		Duration window = properties.getWindow();

		RateLimitDecision decision = limiter.check("allocata:ratelimit:ip:" + address, properties.getRequests(),
				window);
		if (decision.allowed() && isLogin(request)) {
			decision = limiter.check("allocata:ratelimit:login:" + address, properties.getLoginRequests(), window);
		}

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

	private static boolean isLogin(HttpServletRequest request) {
		return "POST".equals(request.getMethod()) && LOGIN_PATH.equals(request.getRequestURI());
	}
}
