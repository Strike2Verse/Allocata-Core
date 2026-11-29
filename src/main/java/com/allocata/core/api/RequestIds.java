package com.allocata.core.api;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Where the ids of the current request are kept while it is handled.
 * The trace filter (added later in Phase 8) stores the trace id here; until then it is empty
 * and trace_id is simply left out of responses.
 */
public final class RequestIds {

	public static final String TRACE_ID_ATTRIBUTE = RequestIds.class.getName() + ".traceId";

	private RequestIds() {
	}

	public static String traceId(HttpServletRequest request) {
		Object value = request.getAttribute(TRACE_ID_ATTRIBUTE);
		return value instanceof String traceId ? traceId : null;
	}
}
