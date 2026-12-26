package com.allocata.core.api;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Gives every request a correlation id: the caller's X-Correlation-ID if it is safe,
 * otherwise a new random one. The id is echoed in the response header, kept on the
 * request, and added to every log line printed while the request is handled.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

	public static final String HEADER = "X-Correlation-ID";

	/** Name of the value in the logging context, used by the log pattern in application.yml. */
	public static final String MDC_KEY = "correlationId";

	/** At most 64 letters, digits, dots, dashes or underscores, so a caller cannot fake log lines. */
	private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String correlationId = safeIdOrNew(request.getHeader(HEADER));

		request.setAttribute(RequestIds.CORRELATION_ID_ATTRIBUTE, correlationId);
		response.setHeader(HEADER, correlationId);
		MDC.put(MDC_KEY, correlationId);
		try {
			chain.doFilter(request, response);
		}
		finally {
			// Threads are reused, so the next request must not inherit this id.
			MDC.remove(MDC_KEY);
		}
	}

	/** Whether the text is a correlation id that may be logged and saved: the rule the request filter applies. */
	public static boolean isSafeId(String candidate) {
		return candidate != null && SAFE_ID.matcher(candidate).matches();
	}

	static String safeIdOrNew(String candidate) {
		if (candidate != null && SAFE_ID.matcher(candidate).matches()) {
			return candidate;
		}
		return UUID.randomUUID().toString();
	}
}
