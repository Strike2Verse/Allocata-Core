package com.allocata.core.security;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.servlet.HandlerExceptionResolver;

import com.allocata.core.api.ApiException;
import com.allocata.core.api.ErrorCode;

import jakarta.servlet.DispatcherType;

/**
 * Security setup. Every request needs a valid token in {@code Authorization: Bearer ...},
 * except logging in and the health check. Spring Security's own resource-server filter reads
 * the token, checks its signature and expiry, and sets the logged-in user for the request.
 * The admin-only rules come in a later step of Phase 9.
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

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http,
			@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) throws Exception {
		// Security rejects a request before any controller runs, so hand the error to the
		// global exception handler to keep the one error format.
		AuthenticationEntryPoint unauthorized = (request, response, exception) -> {
			response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
			errors.resolveException(request, response, null, new ApiException(ErrorCode.UNAUTHORIZED));
		};

		http
				// The token is sent in a header, not a cookie, so CSRF protection does not apply.
				.csrf(AbstractHttpConfigurer::disable)
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.httpBasic(AbstractHttpConfigurer::disable)
				.formLogin(AbstractHttpConfigurer::disable)
				.authorizeHttpRequests(requests -> requests
						.requestMatchers(HttpMethod.POST, "/auth/login").permitAll()
						.requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
						.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
						.anyRequest().authenticated())
				.oauth2ResourceServer(server -> server
						.jwt(Customizer.withDefaults())
						.authenticationEntryPoint(unauthorized))
				.exceptionHandling(handling -> handling.authenticationEntryPoint(unauthorized));
		return http.build();
	}

}
