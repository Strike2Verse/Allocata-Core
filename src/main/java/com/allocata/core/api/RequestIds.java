package com.allocata.core.api;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Where the ids of the current request are kept while it is handled.
 * The correlation id filter stores the correlation id here. The trace filter (added later
 * in Phase 8) stores the trace id; until then it is empty and trace_id is left out of responses.
 */
public final class RequestIds {

	public static final String CORRELATION_ID_ATTRIBUTE = RequestIds.class.getName() + ".correlationId";

	public static final String TRACE_ID_ATTRIBUTE = RequestIds.class.getName() + ".traceId";

	private RequestIds() {
	}

	public static String correlationId(HttpServletRequest request) {
		return stringAttribute(request, CORRELATION_ID_ATTRIBUTE);
	}

	public static String traceId(HttpServletRequest request) {
		return stringAttribute(request, TRACE_ID_ATTRIBUTE);
	}

	private static String stringAttribute(HttpServletRequest request, String name) {
		Object value = request.getAttribute(name);
		return value instanceof String text ? text : null;
	}
}
