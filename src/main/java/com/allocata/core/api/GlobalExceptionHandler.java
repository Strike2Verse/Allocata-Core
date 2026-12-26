package com.allocata.core.api;

import java.util.Locale;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Turns every exception from a controller into the one error format.
 * Unexpected errors return only a generic message; the details go to the server log.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

	/** Errors the app throws on purpose keep their own code and status. */
	@ExceptionHandler(ApiException.class)
	ResponseEntity<ApiResponse<Void>> handleApiException(ApiException e, HttpServletRequest request) {
		return respond(e.code(), e.getMessage(), request);
	}

	/** A request body field failed validation, for example a blank name. */
	@ExceptionHandler(MethodArgumentNotValidException.class)
	ResponseEntity<ApiResponse<Void>> handleInvalidBody(MethodArgumentNotValidException e,
			HttpServletRequest request) {
		String message = e.getBindingResult().getFieldErrors().stream()
				.map(error -> jsonName(error.getField()) + ": " + error.getDefaultMessage())
				.collect(Collectors.joining("; "));
		return respond(ErrorCode.VALIDATION_FAILED,
				message.isEmpty() ? ErrorCode.VALIDATION_FAILED.defaultMessage() : message, request);
	}

	/** A path variable or request parameter failed validation. */
	@ExceptionHandler(HandlerMethodValidationException.class)
	ResponseEntity<ApiResponse<Void>> handleInvalidParameter(HandlerMethodValidationException e,
			HttpServletRequest request) {
		return respond(ErrorCode.VALIDATION_FAILED, ErrorCode.VALIDATION_FAILED.defaultMessage(), request);
	}

	/** Broken or missing JSON body. The parser's own message is not returned, it can expose internals. */
	@ExceptionHandler(HttpMessageNotReadableException.class)
	ResponseEntity<ApiResponse<Void>> handleUnreadableBody(HttpMessageNotReadableException e,
			HttpServletRequest request) {
		return respond(ErrorCode.VALIDATION_FAILED, "The request body could not be read", request);
	}

	/** A value of the wrong type, for example "abc" where an id is expected. */
	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ResponseEntity<ApiResponse<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException e,
			HttpServletRequest request) {
		return respond(ErrorCode.VALIDATION_FAILED, "Parameter '" + e.getName() + "' has an invalid value",
				request);
	}

	@ExceptionHandler(MissingServletRequestParameterException.class)
	ResponseEntity<ApiResponse<Void>> handleMissingParameter(MissingServletRequestParameterException e,
			HttpServletRequest request) {
		return respond(ErrorCode.VALIDATION_FAILED, "Missing parameter '" + e.getParameterName() + "'",
				request);
	}

	@ExceptionHandler(MissingRequestHeaderException.class)
	ResponseEntity<ApiResponse<Void>> handleMissingHeader(MissingRequestHeaderException e,
			HttpServletRequest request) {
		return respond(ErrorCode.VALIDATION_FAILED, "Missing header '" + e.getHeaderName() + "'", request);
	}

	/** No endpoint matches the URL. */
	@ExceptionHandler(NoResourceFoundException.class)
	ResponseEntity<ApiResponse<Void>> handleUnknownUrl(NoResourceFoundException e, HttpServletRequest request) {
		return respond(ErrorCode.NOT_FOUND, ErrorCode.NOT_FOUND.defaultMessage(), request);
	}

	/** The URL exists but not for this method, for example DELETE on a read-only endpoint. */
	@ExceptionHandler(HttpRequestMethodNotSupportedException.class)
	ResponseEntity<ApiResponse<Void>> handleWrongMethod(HttpRequestMethodNotSupportedException e,
			HttpServletRequest request) {
		return respond(ErrorCode.METHOD_NOT_ALLOWED, ErrorCode.METHOD_NOT_ALLOWED.defaultMessage(), request);
	}

	/** Anything else is a bug. The client gets a generic message; the details stay in the log. */
	@ExceptionHandler(Exception.class)
	ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception e, HttpServletRequest request) {
		log.error("Unexpected error, trace_id={}", RequestIds.traceId(request), e);
		return respond(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage(), request);
	}

	/** The API's JSON names are snake_case, so report "starts_at" rather than the Java "startsAt". */
	private static String jsonName(String field) {
		return field.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
	}

	private static ResponseEntity<ApiResponse<Void>> respond(ErrorCode code, String message,
			HttpServletRequest request) {
		ApiResponse<Void> body = ApiResponse.fail(new ApiError(code.name(), message), RequestIds.traceId(request));
		// An error is always JSON, also for a caller that asked for something else, like the event stream.
		return ResponseEntity.status(code.status()).contentType(MediaType.APPLICATION_JSON).body(body);
	}
}
