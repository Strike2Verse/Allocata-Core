package com.allocata.core;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.security.SecurityConfig;

/**
 * Sends real requests through the Spring web layer and checks that every kind of
 * error comes back in the one error format, with nothing internal leaked.
 * Uses a small controller that exists only in this test. No database is needed.
 */
@WebMvcTest(controllers = ErrorFormatTest.TestController.class)
@Import({ ErrorFormatTest.TestController.class, SecurityConfig.class })
class ErrorFormatTest {

	@Autowired
	private MockMvc mockMvc;

	@Test
	void apiExceptionKeepsItsCodeStatusAndMessage() throws Exception {
		expectError(mockMvc.perform(get("/test/not-found")), 404, "NOT_FOUND")
				.andExpect(jsonPath("$.error.message").value("Event not found"));
	}

	@Test
	void apiExceptionWithoutMessageUsesTheDefaultMessage() throws Exception {
		expectError(mockMvc.perform(get("/test/hold-expired")), 410, "HOLD_EXPIRED")
				.andExpect(jsonPath("$.error.message").value(ErrorCode.HOLD_EXPIRED.defaultMessage()));
	}

	@Test
	void brokenJsonBodyIsAValidationError() throws Exception {
		expectError(mockMvc.perform(post("/test/body")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{not json")), 400, "VALIDATION_FAILED")
				.andExpect(jsonPath("$.error.message").value("The request body could not be read"));
	}

	@Test
	void wrongTypeInThePathIsAValidationError() throws Exception {
		expectError(mockMvc.perform(get("/test/events/abc")), 400, "VALIDATION_FAILED")
				.andExpect(jsonPath("$.error.message").value("Parameter 'id' has an invalid value"));
	}

	@Test
	void missingParameterIsAValidationError() throws Exception {
		expectError(mockMvc.perform(get("/test/search")), 400, "VALIDATION_FAILED")
				.andExpect(jsonPath("$.error.message").value("Missing parameter 'q'"));
	}

	@Test
	void missingHeaderIsAValidationError() throws Exception {
		expectError(mockMvc.perform(get("/test/header")), 400, "VALIDATION_FAILED")
				.andExpect(jsonPath("$.error.message").value("Missing header 'X-Test-Header'"));
	}

	@Test
	void unknownUrlIsNotFound() throws Exception {
		expectError(mockMvc.perform(get("/test/does-not-exist")), 404, "NOT_FOUND");
	}

	@Test
	void wrongMethodIsMethodNotAllowed() throws Exception {
		expectError(mockMvc.perform(delete("/test/ok")), 405, "METHOD_NOT_ALLOWED");
	}

	@Test
	void unexpectedErrorReturnsAGenericMessageAndLeaksNothing() throws Exception {
		expectError(mockMvc.perform(get("/test/crash")), 500, "INTERNAL_ERROR")
				.andExpect(jsonPath("$.error.message").value(ErrorCode.INTERNAL_ERROR.defaultMessage()))
				.andExpect(content().string(not(containsString("fake-secret"))))
				.andExpect(content().string(not(containsString("RuntimeException"))))
				.andExpect(content().string(not(containsString("com.allocata"))));
	}

	@Test
	void successUsesTheEnvelopeWithDataAndNoError() throws Exception {
		mockMvc.perform(get("/test/ok"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.success").value(true))
				.andExpect(jsonPath("$.data.name").value("Test Show"))
				.andExpect(jsonPath("$.error").doesNotExist());
	}

	/** Checks the parts every error response shares: status, success false, the code, and no data. */
	private static ResultActions expectError(ResultActions result, int httpStatus, String code) throws Exception {
		return result
				.andExpect(status().is(httpStatus))
				.andExpect(jsonPath("$.success").value(false))
				.andExpect(jsonPath("$.error.code").value(code))
				.andExpect(jsonPath("$.error.message").isNotEmpty())
				.andExpect(jsonPath("$.data").doesNotExist());
	}

	/** Endpoints that fail on purpose. This controller exists only in this test. */
	@RestController
	static class TestController {

		@GetMapping("/test/ok")
		ApiResponse<Map<String, String>> ok() {
			return ApiResponse.ok(Map.of("name", "Test Show"), null);
		}

		@GetMapping("/test/not-found")
		void notFound() {
			throw new ApiException(ErrorCode.NOT_FOUND, "Event not found");
		}

		@GetMapping("/test/hold-expired")
		void holdExpired() {
			throw new ApiException(ErrorCode.HOLD_EXPIRED);
		}

		@PostMapping("/test/body")
		void body(@RequestBody Map<String, Object> body) {
		}

		@GetMapping("/test/events/{id}")
		void event(@PathVariable UUID id) {
		}

		@GetMapping("/test/search")
		void search(@RequestParam String q) {
		}

		@GetMapping("/test/header")
		void header(@RequestHeader("X-Test-Header") String value) {
		}

		@GetMapping("/test/crash")
		void crash() {
			// A fake secret in the message: the test proves it never reaches the client.
			throw new RuntimeException("db connection failed with fake-secret");
		}
	}
}
