package com.allocata.core.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The one shape every API response uses.
 * Success: { "success": true, "data": ..., "trace_id": "..." }
 * Failure: { "success": false, "error": { "code": "...", "message": "..." }, "trace_id": "..." }
 * Null fields are left out, so a success has no "error" and a failure has no "data".
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiResponse<T>(
		boolean success,
		T data,
		@Schema(hidden = true) ApiError error, // failures are described separately
		@JsonProperty("trace_id") String traceId) {

	public static <T> ApiResponse<T> ok(T data, String traceId) {
		return new ApiResponse<>(true, data, null, traceId);
	}

	public static ApiResponse<Void> fail(ApiError error, String traceId) {
		return new ApiResponse<>(false, null, error, traceId);
	}
}
