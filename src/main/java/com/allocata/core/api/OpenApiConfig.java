package com.allocata.core.api;

import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.allocata.core.security.CurrentUser;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;

/**
 * The general facts of the API description. The endpoints themselves are read from the
 * controllers. The page is at {@code /swagger-ui.html} and the file at {@code /v3/api-docs}.
 */
@Configuration
class OpenApiConfig {

	private static final String BEARER = "bearer";

	static {
		// CurrentUser is filled from the token, so it must not look like something a caller sends.
		SpringDocUtils.getConfig().addRequestWrapperToIgnore(CurrentUser.class);
	}

	/** Every endpoint needs a token unless it says otherwise, like the security rules. */
	@Bean
	OpenAPI apiDescription() {
		return new OpenAPI()
				.info(new Info()
						.title("Allocata Core API")
						.version("0.1.0")
						.description("An allocation engine, shown through event ticketing."))
				.components(new Components().addSecuritySchemes(BEARER, new SecurityScheme()
						.type(SecurityScheme.Type.HTTP)
						.scheme("bearer")
						.bearerFormat("JWT")))
				.addSecurityItem(new SecurityRequirement().addList(BEARER));
	}
}
