package com.allocata.core.api;

import org.springframework.http.HttpStatus;

/**
 * Every error code the API can return, each with its fixed HTTP status and a default message.
 * Clients check the code, not the message.
 */
public enum ErrorCode {

	VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "The request is not valid"),
	UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "Login required"),
	FORBIDDEN(HttpStatus.FORBIDDEN, "Not allowed"),
	NOT_FOUND(HttpStatus.NOT_FOUND, "Not found"),
	METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "This method is not supported here"),
	HOLD_ALREADY_EXISTS(HttpStatus.CONFLICT, "You already hold a seat for this event"),
	REQUEST_IN_PROGRESS(HttpStatus.CONFLICT, "The same request is still being processed"),
	INVALID_STATE_TRANSITION(HttpStatus.CONFLICT, "This change is not allowed in the current status"),
	HOLD_EXPIRED(HttpStatus.GONE, "The seat hold has expired"),
	SEATS_SOLD_OUT(HttpStatus.UNPROCESSABLE_CONTENT, "No seats are left"),
	SEATS_AVAILABLE(HttpStatus.CONFLICT, "A seat is available, hold it instead of waiting"),
	RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "Too many requests, try again later"),
	INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Something went wrong");

	private final HttpStatus status;
	private final String defaultMessage;

	ErrorCode(HttpStatus status, String defaultMessage) {
		this.status = status;
		this.defaultMessage = defaultMessage;
	}

	public HttpStatus status() {
		return status;
	}

	public String defaultMessage() {
		return defaultMessage;
	}
}
