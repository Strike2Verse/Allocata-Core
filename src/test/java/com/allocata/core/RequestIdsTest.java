package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ApiResponse;
import com.allocata.core.api.CorrelationIdFilter;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.api.RequestIds;
import com.allocata.core.api.TraceparentFilter;
import com.allocata.core.security.SecurityConfig;
import com.jayway.jsonpath.JsonPath;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Checks the correlation id and traceparent filters through real requests:
 * ids are kept or replaced by the right rules, echoed in the response, matched by
 * trace_id in the body, and cleared from the logging context afterwards.
 * Uses a small controller that exists only in this test. No database is needed.
 */
@WebMvcTest(controllers = RequestIdsTest.TestController.class)
@Import({ RequestIdsTest.TestController.class, SecurityConfig.class })
class RequestIdsTest {

	/** The example trace from the W3C specification. */
	private static final String CALLER_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
	private static final String CALLER_PARENT_ID = "00f067aa0ba902b7";

	private static final String TRACEPARENT_FORMAT = "00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}";

	@Autowired
	private MockMvc mockMvc;

	// Correlation id

	@Test
	void missingCorrelationIdGetsANewUuid() throws Exception {
		String id = send(get("/test/ok")).getHeader(CorrelationIdFilter.HEADER);

		assertThat(id).isNotNull();
		assertThat(UUID.fromString(id)).isNotNull();
	}

	@Test
	void safeCorrelationIdIsEchoed() throws Exception {
		MockHttpServletResponse response = send(get("/test/ok").header(CorrelationIdFilter.HEADER, "order-check-42"));

		assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo("order-check-42");
	}

	/** 65 characters, one more than allowed. Built from literals because annotation values must be constants. */
	private static final String TOO_LONG_ID = "xxxxxxxxxx" + "xxxxxxxxxx" + "xxxxxxxxxx" + "xxxxxxxxxx"
			+ "xxxxxxxxxx" + "xxxxxxxxxx" + "xxxxx";

	@ParameterizedTest
	@ValueSource(strings = { "bad id", "bad!id", TOO_LONG_ID })
	void unsafeCorrelationIdIsReplaced(String unsafe) throws Exception {
		String id = send(get("/test/ok").header(CorrelationIdFilter.HEADER, unsafe))
				.getHeader(CorrelationIdFilter.HEADER);

		assertThat(id).isNotEqualTo(unsafe);
		assertThat(UUID.fromString(id)).isNotNull();
	}

	@Test
	void eachRequestGetsItsOwnCorrelationId() throws Exception {
		String first = send(get("/test/ok")).getHeader(CorrelationIdFilter.HEADER);
		String second = send(get("/test/ok")).getHeader(CorrelationIdFilter.HEADER);

		assertThat(first).isNotEqualTo(second);
	}

	// Traceparent

	@Test
	void missingTraceparentStartsANewSampledTrace() throws Exception {
		String traceparent = send(get("/test/ok")).getHeader(TraceparentFilter.HEADER);

		assertThat(traceparent).matches(TRACEPARENT_FORMAT).endsWith("-01");
	}

	@Test
	void validTraceparentKeepsTheTraceIdAndFlagsWithANewParentId() throws Exception {
		String traceparent = send(get("/test/ok")
				.header(TraceparentFilter.HEADER, "00-" + CALLER_TRACE_ID + "-" + CALLER_PARENT_ID + "-00"))
				.getHeader(TraceparentFilter.HEADER);

		assertThat(traceparent).matches(TRACEPARENT_FORMAT);
		assertThat(traceIdOf(traceparent)).isEqualTo(CALLER_TRACE_ID);
		assertThat(parentIdOf(traceparent)).isNotEqualTo(CALLER_PARENT_ID);
		assertThat(traceparent).endsWith("-00");
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01", // uppercase hex
			"01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", // unknown version
			"00-00000000000000000000000000000000-00f067aa0ba902b7-01", // all-zero trace id
			"00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01", // all-zero parent id
			"00-4bf92f3577b34da6a3ce929d0e0e47-00f067aa0ba902b7-01", // trace id too short
			"not-a-traceparent" })
	void invalidTraceparentStartsANewTrace(String invalid) throws Exception {
		String traceparent = send(get("/test/ok").header(TraceparentFilter.HEADER, invalid))
				.getHeader(TraceparentFilter.HEADER);

		assertThat(traceparent).matches(TRACEPARENT_FORMAT).endsWith("-01");
		assertThat(traceIdOf(traceparent)).isNotEqualToIgnoringCase(CALLER_TRACE_ID);
	}

	// Linking the ids to the body and cleaning up

	@Test
	void errorBodyTraceIdMatchesTheTraceparentHeader() throws Exception {
		MockHttpServletResponse response = send(get("/test/fail"));

		assertThat(response.getStatus()).isEqualTo(404);
		assertThat(traceIdInBody(response)).isEqualTo(traceIdOf(response.getHeader(TraceparentFilter.HEADER)));
	}

	@Test
	void successBodyTraceIdMatchesTheTraceparentHeader() throws Exception {
		MockHttpServletResponse response = send(get("/test/ok")
				.header(TraceparentFilter.HEADER, "00-" + CALLER_TRACE_ID + "-" + CALLER_PARENT_ID + "-01"));

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(traceIdInBody(response)).isEqualTo(CALLER_TRACE_ID);
	}

	@Test
	void idsAreRemovedFromTheLoggingContextAfterTheRequest() throws Exception {
		send(get("/test/ok"));

		assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
		assertThat(MDC.get(TraceparentFilter.MDC_KEY)).isNull();
	}

	// Helpers

	private MockHttpServletResponse send(MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request).andReturn().getResponse();
	}

	/** "00-{trace id}-{parent id}-{flags}": the trace id is the second part. */
	private static String traceIdOf(String traceparent) {
		return traceparent.split("-")[1];
	}

	private static String parentIdOf(String traceparent) {
		return traceparent.split("-")[2];
	}

	private static String traceIdInBody(MockHttpServletResponse response) throws Exception {
		return JsonPath.read(response.getContentAsString(), "$.trace_id");
	}

	/** One endpoint that succeeds and one that fails. This controller exists only in this test. */
	@RestController
	static class TestController {

		@GetMapping("/test/ok")
		ApiResponse<Map<String, String>> ok(HttpServletRequest request) {
			return ApiResponse.ok(Map.of("name", "Test Show"), RequestIds.traceId(request));
		}

		@GetMapping("/test/fail")
		void fail() {
			throw new ApiException(ErrorCode.NOT_FOUND, "Event not found");
		}
	}
}
