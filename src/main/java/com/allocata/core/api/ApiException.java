package com.allocata.core.api;

/**
 * An expected error the app throws on purpose, for example
 * {@code throw new ApiException(ErrorCode.NOT_FOUND, "Event not found")}.
 * The global handler turns it into the error format with the code's HTTP status.
 */
public class ApiException extends RuntimeException {

	private final ErrorCode code;

	public ApiException(ErrorCode code) {
		this(code, code.defaultMessage());
	}

	public ApiException(ErrorCode code, String message) {
		super(message);
		this.code = code;
	}

	public ErrorCode code() {
		return code;
	}
}
