package com.allocata.core.ratelimit;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** Puts the {@link RateLimitFilter} in the filter chain. */
@Configuration
class RateLimitConfig {

	/** After the correlation and trace id filters, so a refused request carries both ids. */
	private static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 2;

	@Bean
	FilterRegistrationBean<RateLimitFilter> rateLimitFilter(RateLimiter limiter, RateLimitProperties properties,
			@Qualifier("handlerExceptionResolver") ObjectProvider<HandlerExceptionResolver> errors) {
		FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(
				new RateLimitFilter(limiter, properties, errors));
		registration.setOrder(ORDER);
		return registration;
	}
}
