package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import com.allocata.core.settlement.SettlementProperties;

/** The settings in {@code allocata.settlement.*}. No database or Spring context is needed. */
class SettlementSettingsTest {

	@Test
	void withoutSettingsTheJobStartsAfterThirtySecondsRunsEveryHourAndTakesFivePercent() {
		SettlementProperties settings = new SettlementProperties();

		assertThat(settings.getInitialDelay()).isEqualTo(Duration.ofSeconds(30));
		assertThat(settings.getDelay()).isEqualTo(Duration.ofHours(1));
		assertThat(settings.getFeePercent()).isEqualTo(5);
		settings.check();
	}

	@Test
	void theSettingNamesInTheConfigurationAreRead() {
		Map<String, String> yaml = Map.of(
				"allocata.settlement.initial-delay", "5s",
				"allocata.settlement.delay", "2h",
				"allocata.settlement.fee-percent", "12");

		SettlementProperties settings = new Binder(new MapConfigurationPropertySource(yaml))
				.bind("allocata.settlement", SettlementProperties.class).get();

		assertThat(settings.getInitialDelay()).isEqualTo(Duration.ofSeconds(5));
		assertThat(settings.getDelay()).isEqualTo(Duration.ofHours(2));
		assertThat(settings.getFeePercent()).isEqualTo(12);
	}

	@Test
	void theEdgesAreAllowedAndSettingsThatMakeNoSenseAreRefused() {
		settings(0, 1, 0).check();
		settings(0, 1, 100).check();

		assertThatThrownBy(() -> settings(0, 1, -1).check()).hasMessageContaining("fee-percent");
		assertThatThrownBy(() -> settings(0, 1, 101).check()).hasMessageContaining("fee-percent");
		assertThatThrownBy(() -> settings(0, 0, 5).check()).hasMessageContaining("delay");
		assertThatThrownBy(() -> settings(-1, 1, 5).check()).hasMessageContaining("initial-delay");
	}

	private static SettlementProperties settings(long initialDelaySeconds, long delaySeconds, int feePercent) {
		SettlementProperties settings = new SettlementProperties();
		settings.setInitialDelay(Duration.ofSeconds(initialDelaySeconds));
		settings.setDelay(Duration.ofSeconds(delaySeconds));
		settings.setFeePercent(feePercent);
		return settings;
	}
}
