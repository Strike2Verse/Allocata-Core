package com.allocata.core;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Checks that the API description and its web page open without a login and are correct. */
@SpringBootTest(properties = "allocata.jwt.secret=test-only-secret-with-at-least-32-characters")
@AutoConfigureMockMvc
@Testcontainers
class OpenApiTest {

	// Same image as docker-compose.yml, so the test matches the real database.
	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	/** Points the app and Flyway at the container instead of the local stack. */
	@DynamicPropertySource
	static void databaseProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
		registry.add("spring.datasource.username", POSTGRES::getUsername);
		registry.add("spring.datasource.password", POSTGRES::getPassword);
		registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
		registry.add("spring.flyway.user", POSTGRES::getUsername);
		registry.add("spring.flyway.password", POSTGRES::getPassword);
	}

	@Autowired
	private MockMvc mockMvc;

	@Test
	void descriptionListsTheEndpointsWithoutALogin() throws Exception {
		mockMvc.perform(get("/v3/api-docs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.info.title").value("Allocata Core API"))
				.andExpect(jsonPath("$.paths['/auth/login']").exists())
				.andExpect(jsonPath("$.paths['/events']").exists())
				.andExpect(jsonPath("$.paths['/admin/events']").exists())
				.andExpect(jsonPath("$.paths['/events/{eventId}/seats']").exists())
				.andExpect(jsonPath("$.components.securitySchemes.bearer.scheme").value("bearer"));
	}

	@Test
	void onlyRealInputsAreShownAndLoginNeedsNoToken() throws Exception {
		mockMvc.perform(get("/v3/api-docs"))
				.andExpect(jsonPath("$.paths['/events'].get.parameters[*].name",
						containsInAnyOrder("page", "size", "sort")))
				.andExpect(jsonPath("$.paths['/auth/login'].post.security", empty()));
	}

	@Test
	void endpointsListTheErrorsTheyCanReturn() throws Exception {
		mockMvc.perform(get("/v3/api-docs"))
				.andExpect(jsonPath("$.paths['/admin/events/{eventId}/seats'].post.responses.keys()",
						containsInAnyOrder("201", "400", "401", "403", "404", "429")))
				.andExpect(jsonPath("$.paths['/events'].get.responses.keys()",
						containsInAnyOrder("200", "400", "401", "429")))
				.andExpect(jsonPath("$.paths['/events/{id}'].get.responses['404'].description").value("NOT_FOUND"));
	}

	@Test
	void successResponsesHaveNoErrorField() throws Exception {
		mockMvc.perform(get("/v3/api-docs"))
				.andExpect(jsonPath("$.components.schemas.ApiResponseEventResponse.properties.data").exists())
				.andExpect(jsonPath("$.components.schemas.ApiResponseEventResponse.properties.error").doesNotExist())
				.andExpect(jsonPath("$.components.schemas.ErrorResponse.properties.error").exists());
	}

	@Test
	void webPageOpensWithoutALogin() throws Exception {
		mockMvc.perform(get("/swagger-ui.html")).andExpect(status().is3xxRedirection());
		mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
	}
}
