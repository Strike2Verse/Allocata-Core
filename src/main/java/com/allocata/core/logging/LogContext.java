package com.allocata.core.logging;

import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.MDC;

import com.allocata.core.api.CorrelationIdFilter;
import com.allocata.core.api.TraceparentFilter;

/**
 * Puts an id in the logging context for the work of one scheduled run, so that every log line of the run
 * shows it, like a request's lines show the request's correlation id. It uses the same name, {@code correlationId},
 * so the JSON log has one field for both, and an event written to the outbox during a run can carry the id of the
 * run in the same way as the id of a request.
 *
 * <p>Use it in a try-with-resources block: the id is taken out again when the block ends, because the scheduler
 * reuses its threads and the next run must not inherit it.
 * <pre>
 * try (LogContext.Run run = LogContext.startRun("settlement")) {
 *     ...
 * }
 * </pre>
 */
public final class LogContext {

	/** At most 40 letters, digits, dots, dashes or underscores, so the id stays inside what a correlation id may be. */
	private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,40}");

	/** A trace id as the traceparent filter makes it: 32 lowercase hex digits. */
	private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");

	private LogContext() {
	}

	/**
	 * The correlation id in the logging context now, or null if there is none or it is not a safe id. The id
	 * of a request or a scheduled run is always safe; the check only keeps an odd value out of a database column.
	 */
	public static String correlationId() {
		String id = MDC.get(CorrelationIdFilter.MDC_KEY);
		return CorrelationIdFilter.isSafeId(id) ? id : null;
	}

	/** The trace id in the logging context now, or null if there is none or it is not 32 lowercase hex digits. */
	public static String traceId() {
		String id = MDC.get(TraceparentFilter.MDC_KEY);
		return id != null && TRACE_ID.matcher(id).matches() ? id : null;
	}

	/**
	 * Puts ids that came from outside, such as the headers of a queue message, in the logging context. An id that is
	 * missing or not safe is left out, so a message cannot fake log lines. Closing the result takes both ids out
	 * again. Use it on a thread that has no ids of its own, like the thread of a queue consumer.
	 */
	public static Restored restore(String correlationId, String traceId) {
		if (CorrelationIdFilter.isSafeId(correlationId)) {
			MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
		}
		if (traceId != null && TRACE_ID.matcher(traceId).matches()) {
			MDC.put(TraceparentFilter.MDC_KEY, traceId);
		}
		return () -> {
			MDC.remove(CorrelationIdFilter.MDC_KEY);
			MDC.remove(TraceparentFilter.MDC_KEY);
		};
	}

	/** Ids put in the logging context by {@link #restore}. Closing it takes them out. */
	public interface Restored extends AutoCloseable {

		@Override
		void close();
	}

	/**
	 * Starts a run: sets the id {@code <jobName>-<8 hex>}, for example {@code settlement-3f2a9c1e}, in the logging
	 * context.
	 *
	 * @throws IllegalArgumentException if the name is not made of letters, digits, dots, dashes and underscores
	 */
	public static Run startRun(String jobName) {
		if (jobName == null || !SAFE_NAME.matcher(jobName).matches()) {
			throw new IllegalArgumentException("A run name is 1 to 40 letters, digits, dots, dashes or underscores");
		}
		String id = jobName + "-" + UUID.randomUUID().toString().substring(0, 8);
		String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
		MDC.put(CorrelationIdFilter.MDC_KEY, id);
		return new Run(id, previous);
	}

	/** One run in progress. Closing it takes the id out of the logging context, or puts back the one that was there. */
	public static final class Run implements AutoCloseable {

		private final String id;
		private final String previous;

		private Run(String id, String previous) {
			this.id = id;
			this.previous = previous;
		}

		/** The id of this run. */
		public String id() {
			return id;
		}

		@Override
		public void close() {
			if (previous == null) {
				MDC.remove(CorrelationIdFilter.MDC_KEY);
			}
			else {
				MDC.put(CorrelationIdFilter.MDC_KEY, previous);
			}
		}
	}
}
