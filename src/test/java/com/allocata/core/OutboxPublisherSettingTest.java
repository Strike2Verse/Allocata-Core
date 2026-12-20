package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.allocata.core.outbox.LoggingOutboxPublisher;
import com.allocata.core.outbox.OutboxPublisher;
import com.allocata.core.outbox.RabbitOutboxPublisher;

/**
 * Checks that the setting {@code allocata.outbox.publisher} picks exactly one publisher: RabbitMQ
 * unless it says {@code logging}. No RabbitMQ is needed, because nothing connects.
 */
class OutboxPublisherSettingTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			// Like the real app, so a value such as 5s can become a Duration.
			.withInitializer(context -> context.getBeanFactory()
					.setConversionService(ApplicationConversionService.getSharedInstance()))
			.withBean(RabbitTemplate.class, () -> new RabbitTemplate(new CachingConnectionFactory()))
			.withUserConfiguration(LoggingOutboxPublisher.class, RabbitOutboxPublisher.class);

	@Test
	void withoutTheSettingRabbitMqIsUsed() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(OutboxPublisher.class);
			assertThat(context).hasSingleBean(RabbitOutboxPublisher.class);
		});
	}

	@Test
	void rabbitUsesRabbitMq() {
		runner.withPropertyValues("allocata.outbox.publisher=rabbit").run(context -> {
			assertThat(context).hasSingleBean(OutboxPublisher.class);
			assertThat(context).hasSingleBean(RabbitOutboxPublisher.class);
		});
	}

	@Test
	void loggingUsesTheLoggingPublisher() {
		runner.withPropertyValues("allocata.outbox.publisher=logging").run(context -> {
			assertThat(context).hasSingleBean(OutboxPublisher.class);
			assertThat(context).hasSingleBean(LoggingOutboxPublisher.class);
		});
	}
}
