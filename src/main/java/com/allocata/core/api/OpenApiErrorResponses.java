package com.allocata.core.api;

import java.util.Arrays;
import java.util.Map;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.media.BooleanSchema;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;

/**
 * Adds the error responses of every endpoint to the API description. They follow from what the
 * endpoint is, by the same rules the app applies, so a new endpoint gets them without extra code.
 */
@Configuration
class OpenApiErrorResponses {

	private static final String SCHEMA = "ErrorResponse";

	private static final String LOGIN_PATH = "/auth/login";

	@Bean
	OpenApiCustomizer errorResponses() {
		return api -> {
			api.getComponents().addSchemas(SCHEMA, errorSchema());
			api.getPaths().forEach((path, item) -> item.readOperations()
					.forEach(operation -> addErrors(path, operation)));
		};
	}

	private static void addErrors(String path, Operation operation) {
		boolean takesInput = operation.getRequestBody() != null
				|| (operation.getParameters() != null && !operation.getParameters().isEmpty());
		if (takesInput) {
			add(operation, ErrorCode.VALIDATION_FAILED, ErrorCode.VALIDATION_FAILED.defaultMessage());
		}
		if (path.equals(LOGIN_PATH)) {
			add(operation, ErrorCode.UNAUTHORIZED, "Invalid email or password");
		}
		else {
			add(operation, ErrorCode.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.defaultMessage());
		}
		// Every request is counted before anything else, so every endpoint can answer 429.
		add(operation, ErrorCode.RATE_LIMITED, ErrorCode.RATE_LIMITED.defaultMessage());
		if (path.startsWith("/admin/")) {
			add(operation, ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage());
		}
		if (path.endsWith("/holds")) {
			add(operation, ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage());
			add(operation, ErrorCode.HOLD_ALREADY_EXISTS, ErrorCode.HOLD_ALREADY_EXISTS.defaultMessage());
			add(operation, ErrorCode.SEATS_SOLD_OUT, "This seat is already taken");
		}
		if (path.equals("/orders")) {
			add(operation, ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage());
			add(operation, ErrorCode.NOT_FOUND, "Hold not found");
			add(operation, ErrorCode.HOLD_EXPIRED, ErrorCode.HOLD_EXPIRED.defaultMessage());
			add(operation, ErrorCode.INVALID_STATE_TRANSITION, "This event is not on sale");
		}
		// A path with an id in it can point at something that is not there.
		if (path.contains("{")) {
			add(operation, ErrorCode.NOT_FOUND, "Event not found");
		}
		if (path.endsWith("/release")) {
			add(operation, ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage());
			add(operation, ErrorCode.NOT_FOUND, "Hold not found");
			add(operation, ErrorCode.HOLD_EXPIRED, ErrorCode.HOLD_EXPIRED.defaultMessage());
		}
	}

	private static void add(Operation operation, ErrorCode code, String message) {
		Object example = Map.of(
				"success", false,
				"error", Map.of("code", code.name(), "message", message),
				"trace_id", "4bf92f3577b34da6a3ce929d0e0e4736");
		MediaType body = new MediaType()
				.schema(new Schema<>().$ref("#/components/schemas/" + SCHEMA))
				.example(example);

		operation.getResponses().addApiResponse(String.valueOf(code.status().value()), new ApiResponse()
				.description(code.name())
				.content(new Content().addMediaType("application/json", body)));
	}

	private static Schema<?> errorSchema() {
		StringSchema code = new StringSchema();
		code.setEnum(Arrays.stream(ErrorCode.values()).map(Enum::name).toList());

		return new ObjectSchema()
				.addProperty("success", new BooleanSchema())
				.addProperty("error", new ObjectSchema()
						.addProperty("code", code)
						.addProperty("message", new StringSchema()))
				.addProperty("trace_id", new StringSchema());
	}
}
