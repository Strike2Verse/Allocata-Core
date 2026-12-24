package com.allocata.core.breaker;

import java.util.Arrays;

/**
 * Remembers whether each of the last few calls worked. Once it is full, a new outcome pushes the
 * oldest one out, so it always describes the most recent calls and old trouble is forgotten.
 *
 * <p>It is not safe to use from several threads at once. The breaker that owns it takes care of that.
 */
class CallWindow {

	/** One slot per remembered call: true if the call worked. The next write goes to {@code next}. */
	private final boolean[] worked;
	private int next;
	private int count;
	private int failures;

	CallWindow(int size) {
		if (size < 1) {
			throw new IllegalArgumentException("The window must remember at least one call, not " + size);
		}
		this.worked = new boolean[size];
	}

	void record(boolean success) {
		if (count == worked.length) {
			// Full: the slot we are about to overwrite holds the oldest call. Forget it first.
			if (!worked[next]) {
				failures--;
			}
		}
		else {
			count++;
		}
		worked[next] = success;
		if (!success) {
			failures++;
		}
		next = (next + 1) % worked.length;
	}

	/** Forgets every call, as if the window was new. */
	void clear() {
		Arrays.fill(worked, false);
		next = 0;
		count = 0;
		failures = 0;
	}

	/** How many calls are remembered, up to the size of the window. */
	int size() {
		return count;
	}

	/** How many of the remembered calls failed. */
	int failures() {
		return failures;
	}
}
