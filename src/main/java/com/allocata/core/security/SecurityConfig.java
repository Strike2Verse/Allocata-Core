package com.allocata.core.security;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.servlet.HandlerExceptionResolver;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;
import com.allocata.core.user.UserRole;

import jakarta.servlet.DispatcherType;

/**
 * Security setup. Every request needs a valid token in {@code Authorization: Bearer ...},
 * except logging in, the health check and the API description. Spring Security's own resource-server filter reads
 * the token, checks its signature and expiry, and sets the logged-in user for the request.
 * Routes under {@code /admin} also need the {@code ADMIN} role, and
 * holding a seat needs the {@code BUYER} role.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

	/** Passwords are stored only as BCrypt hashes, never as plain text. */
	@Bean
	PasswordEncoder passwordEncoder() {
		return new BCryptPasswordEncoder();
	}

	/** Accepts only HS256 tokens signed with our secret and not yet expired. */
	@Bean
	JwtDecoder jwtDecoder(JwtProperties properties) {
		return NimbusJwtDecoder.withSecretKey(properties.signingKey()).macAlgorithm(MacAlgorithm.HS256).build();
	}

	/** Turns the token's role claim into the authority that {@code hasRole} checks, like ROLE_ADMIN. */
	private static JwtAuthenticationConverter roleConverter() {
		JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
		authorities.setAuthoritiesClaimName(TokenService.ROLE_CLAIM);
		authorities.setAuthorityPrefix("ROLE_");

		JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
		converter.setJwtGrantedAuthoritiesConverter(authorities);
		return converter;
	}

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http,
			@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) throws Exception {
		// Security rejects a request before any controller runs, so hand the error to the
		// global exception handler to keep the one error format.
		AuthenticationEntryPoint unauthorized = (request, response, exception) -> {
			response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
			errors.resolveException(request, response, null, new ApiException(ErrorCode.UNAUTHORIZED));
		};

		// A valid token without the needed role: the caller is known, but not allowed.
		AccessDeniedHandler forbidden = (request, response, exception) -> errors.resolveException(request, response,
				null, new ApiException(ErrorCode.FORBIDDEN));

		http
				// The token is sent in a header, not a cookie, so CSRF protection does not apply.
				.csrf(AbstractHttpConfigurer::disable)
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.httpBasic(AbstractHttpConfigurer::disable)
				.formLogin(AbstractHttpConfigurer::disable)
				.authorizeHttpRequests(requests -> requests
						.requestMatchers(HttpMethod.POST, "/auth/login").permitAll()
						.requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
						// The API description only. Calling the endpoints it lists still needs a token.
						.requestMatchers("/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**")
						.permitAll()
						.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
						.requestMatchers("/admin/**").hasRole(UserRole.ADMIN.name())
						.requestMatchers("/chaos/**").hasRole(UserRole.ADMIN.name())
						.requestMatchers(HttpMethod.POST, "/events/*/holds").hasRole(UserRole.BUYER.name())
						.requestMatchers(HttpMethod.POST, "/events/*/waitlist").hasRole(UserRole.BUYER.name())
						.requestMatchers(HttpMethod.GET, "/events/*/waitlist/me").hasRole(UserRole.BUYER.name())
						.requestMatchers(HttpMethod.POST, "/orders").hasRole(UserRole.BUYER.name())
						.requestMatchers(HttpMethod.POST, "/holds/*/release").hasRole(UserRole.BUYER.name())
						.requestMatchers(HttpMethod.POST, "/ledger/charges").hasRole(UserRole.BUYER.name())
						.requestMatchers(HttpMethod.GET, "/ledger/balance").hasRole(UserRole.ADMIN.name())
						.requestMatchers(HttpMethod.GET, "/ledger/reconciliation").hasRole(UserRole.ADMIN.name())
						.requestMatchers(HttpMethod.GET, "/telemetry/events").hasRole(UserRole.ADMIN.name())
						.anyRequest().authenticated())
				.oauth2ResourceServer(server -> server
						.jwt(jwt -> jwt.jwtAuthenticationConverter(roleConverter()))
						.authenticationEntryPoint(unauthorized)
						.accessDeniedHandler(forbidden))
				.exceptionHandling(handling -> handling
						.authenticationEntryPoint(unauthorized)
						.accessDeniedHandler(forbidden));
		return http.build();
	}

}
