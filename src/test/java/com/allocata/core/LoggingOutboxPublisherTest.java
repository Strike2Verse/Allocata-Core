package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import com.allocata.core.outbox.LoggingOutboxPublisher;
import com.allocata.core.outbox.OutboxEvent;
import com.allocata.core.outbox.OutboxEventTypes;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Checks that the logging publisher writes the event type and the ids to the log, and never
 * the payload. It needs no database and no Spring. All data here is fake.
 */
class LoggingOutboxPublisherTest {

	private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
	private Logger logger;

	@BeforeEach
	void startCapturing() {
		logger = (Logger) LoggerFactory.getLogger(LoggingOutboxPublisher.class);
		logged.start();
		logger.addAppender(logged);
	}

	@AfterEach
	void stopCapturing() {
		logger.detachAppender(logged);
	}

	@Test
	void logsTheTypeAndTheIdsButNotThePayload() {
		UUID eventId = UUID.randomUUID();
		UUID tenantId = UUID.randomUUID();
		UUID aggregateId = UUID.randomUUID();
		OutboxEvent event = new OutboxEvent(tenantId, OutboxEventTypes.HOLD_CREATED, aggregateId,
				"{\"note\":\"fake-payload-text\"}");
		ReflectionTestUtils.setField(event, "id", eventId);

		new LoggingOutboxPublisher().publish(event);

		assertThat(logged.list).hasSize(1);
		String line = logged.list.get(0).getFormattedMessage();
		assertThat(line).contains("HOLD_CREATED", eventId.toString(), aggregateId.toString(), tenantId.toString());
		assertThat(line).doesNotContain("fake-payload-text");
	}
}
