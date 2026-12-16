package com.allocata.core.idempotency;

import java.util.regex.Pattern;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;

/**
 * The value a client sends to mark one action. A retry of the same action sends the same value.
 * The server does not remember it yet; it only checks that it is there and well formed.
 */
public final class IdempotencyKey {

	public static final String HEADER = "Idempotency-Key";

	// A UUID fits. The limits matter because the key becomes part of a Redis key name.
	private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	private IdempotencyKey() {
	}

	/** Throws VALIDATION_FAILED for a key that is empty, too long or has other characters. */
	public static void check(String key) {
		if (!VALID.matcher(key).matches()) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED,
					HEADER + " must be 1 to 64 letters, digits, dots, dashes or underscores");
		}
	}
}
