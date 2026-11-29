package com.allocata.core.api;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Matcher;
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
 * Handles the W3C traceparent header: "00-{32 hex trace id}-{16 hex parent id}-{2 hex flags}".
 * A valid incoming header continues the caller's trace with a new parent id for this service;
 * a missing or invalid one starts a new trace. The trace id is returned in the traceparent
 * response header, kept on the request (it becomes trace_id in response bodies), and added
 * to every log line. Runs right after the correlation id filter.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class TraceparentFilter extends OncePerRequestFilter {

	public static final String HEADER = "traceparent";

	/** Name of the value in the logging context, used by the log pattern in application.yml. */
	public static final String MDC_KEY = "traceId";

	private static final Pattern TRACEPARENT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");

	private static final String ZERO_TRACE_ID = "0".repeat(32);
	private static final String ZERO_PARENT_ID = "0".repeat(16);

	/** Flags for a new trace: 01 means "sampled", asking tracing tools to record it. */
	private static final String NEW_TRACE_FLAGS = "01";

	private static final SecureRandom RANDOM = new SecureRandom();
	private static final HexFormat HEX = HexFormat.of();

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String traceparent = continueOrStart(request.getHeader(HEADER));
		String traceId = traceparent.substring(3, 35);

		request.setAttribute(RequestIds.TRACE_ID_ATTRIBUTE, traceId);
		response.setHeader(HEADER, traceparent);
		MDC.put(MDC_KEY, traceId);
		try {
			chain.doFilter(request, response);
		}
		finally {
			// Threads are reused, so the next request must not inherit this id.
			MDC.remove(MDC_KEY);
		}
	}

	/** Keeps a valid caller's trace id and flags with a new parent id, or starts a new trace. */
	static String continueOrStart(String incoming) {
		if (incoming != null) {
			Matcher parts = TRACEPARENT.matcher(incoming);
			if (parts.matches() && !parts.group(1).equals(ZERO_TRACE_ID) && !parts.group(2).equals(ZERO_PARENT_ID)) {
				return "00-" + parts.group(1) + "-" + randomHex(8) + "-" + parts.group(3);
			}
		}
		return "00-" + randomHex(16) + "-" + randomHex(8) + "-" + NEW_TRACE_FLAGS;
	}

	/** Random lowercase hex, two characters per byte; all zeros is retried because it is invalid. */
	private static String randomHex(int bytes) {
		byte[] value = new byte[bytes];
		String hex;
		do {
			RANDOM.nextBytes(value);
			hex = HEX.formatHex(value);
		}
		while (hex.chars().allMatch(c -> c == '0'));
		return hex;
	}
}
