package com.allocata.core.ratelimit;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Settings for the rate limiter, read from {@code allocata.rate-limit.*} in application.yml. A
 * limit of zero would block everyone, so it stops the app from starting instead.
 */
@Component
@ConfigurationProperties(prefix = "allocata.rate-limit")
public class RateLimitProperties {

	/** Requests one IP address may make in the window. */
	private int requests = 100;

	/** Login attempts one IP address may make in the window. Lower, so passwords cannot be tried quickly. */
	private int loginRequests = 10;

	private Duration window = Duration.ofMinutes(1);

	@PostConstruct
	void check() {
		if (requests <= 0 || loginRequests <= 0) {
			throw new IllegalStateException("The rate limits must be greater than zero");
		}
		if (window == null || window.isZero() || window.isNegative()) {
			throw new IllegalStateException("The rate limit window must be greater than zero");
		}
	}

	public int getRequests() {
		return requests;
	}

	public void setRequests(int requests) {
		this.requests = requests;
	}

	public int getLoginRequests() {
		return loginRequests;
	}

	public void setLoginRequests(int loginRequests) {
		this.loginRequests = loginRequests;
	}

	public Duration getWindow() {
		return window;
	}

	public void setWindow(Duration window) {
		this.window = window;
	}

}
