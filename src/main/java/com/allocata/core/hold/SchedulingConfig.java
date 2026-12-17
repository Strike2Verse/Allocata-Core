package com.allocata.core.hold;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on {@code @Scheduled}, which the hold expiry sweep needs. */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
