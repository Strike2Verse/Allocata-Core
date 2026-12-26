package com.allocata.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import com.allocata.core.hold.HoldExpiryService;
import com.allocata.core.hold.HoldExpirySweeper;
import com.allocata.core.hold.HoldStatus;
import com.allocata.core.hold.SeatClaimer;
import com.allocata.core.hold.SeatHold;
import com.allocata.core.hold.SeatHoldRepository;
import com.allocata.core.logging.LogContext;
import com.allocata.core.outbox.OutboxRelay;
import com.allocata.core.chaos.FaultStore;
import com.allocata.core.outbox.OutboxRelayJob;
import com.allocata.core.reconciliation.ReconciliationJob;
import com.allocata.core.reconciliation.ReconciliationService;
import com.allocata.core.settlement.SettlementJob;
import com.allocata.core.settlement.SettlementProperties;
import com.allocata.core.settlement.SettlementService;
import com.allocata.core.tenant.TenantRepository;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

/**
 * The run id of a scheduled run. The helper is tested on its own, and then each of the four jobs is called by hand,
 * with its services replaced by mocks, to see that every line it logs shows one run id and that the id is gone when
 * the run ends. No Spring and no containers, so this is quick.
 */
class LogContextTest {

	private static final String KEY = "correlationId";

	/** Same rule as the request filter: a correlation id is at most 64 letters, digits, dots, dashes or underscores. */
	private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	/** One line of the log, with the id that was in the logging context when it was written. */
	private record Line(Level level, String message, String correlationId) {
	}

	/**
	 * Reads the id when the line is written, because the context is empty again after the run. Only the lines of
	 * the test's own thread are kept: an app of an earlier test class can still have jobs running on other threads.
	 */
	private static final class Lines extends AppenderBase<ILoggingEvent> {
		final List<Line> lines = new CopyOnWriteArrayList<>();
		private final String threadName = Thread.currentThread().getName();

		@Override
		protected void append(ILoggingEvent event) {
			if (threadName.equals(event.getThreadName())) {
				lines.add(new Line(event.getLevel(), event.getFormattedMessage(), event.getMDCPropertyMap().get(KEY)));
			}
		}
	}

	private final Logger rootLog = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
	private final Lines lines = new Lines();

	@BeforeEach
	void listen() {
		MDC.remove(KEY);
		lines.start();
		rootLog.addAppender(lines);
	}

	@AfterEach
	void stopListening() {
		rootLog.detachAppender(lines);
		MDC.remove(KEY);
	}

	@Test
	void aRunSetsAnIdWithTheNameAndRemovesItAtTheEnd() {
		String inside;
		try (LogContext.Run run = LogContext.startRun("settlement")) {
			inside = MDC.get(KEY);
			assertThat(inside).isEqualTo(run.id()).startsWith("settlement-").matches(SAFE_ID);
		}

		assertThat(MDC.get(KEY)).isNull();
	}

	@Test
	void twoRunsHaveDifferentIds() {
		String first;
		String second;
		try (LogContext.Run run = LogContext.startRun("settlement")) {
			first = run.id();
		}
		try (LogContext.Run run = LogContext.startRun("settlement")) {
			second = run.id();
		}

		assertThat(first).isNotEqualTo(second);
	}

	@Test
	void aRunPutsBackTheIdThatWasThereBefore() {
		MDC.put(KEY, "request-1");

		try (LogContext.Run run = LogContext.startRun("settlement")) {
			assertThat(MDC.get(KEY)).isEqualTo(run.id());
		}

		assertThat(MDC.get(KEY)).isEqualTo("request-1");
	}

	@Test
	void theIdIsRemovedEvenWhenTheRunThrows() {
		assertThatThrownBy(() -> {
			try (LogContext.Run ignored = LogContext.startRun("settlement")) {
				throw new IllegalStateException("test failure");
			}
		}).isInstanceOf(IllegalStateException.class);

		assertThat(MDC.get(KEY)).isNull();
	}

	@Test
	void aNameThatCouldFakeALogLineIsRefused() {
		assertThatThrownBy(() -> LogContext.startRun("a b")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> LogContext.startRun("a\nb")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> LogContext.startRun("")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> LogContext.startRun(null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> LogContext.startRun("x".repeat(41))).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void theSettlementJobLogsUnderOneRunId() {
		SettlementService settlement = mock(SettlementService.class);
		when(settlement.settleDueDays(5)).thenReturn(new SettlementService.Run(2, 1));

		new SettlementJob(settlement, new SettlementProperties()).run();

		assertThat(lines.lines).extracting(Line::message).contains("Settled 2 days, 1 failed");
		assertOneRunId("settlement-");
	}

	@Test
	void theSettlementJobLogsAFailedRunUnderTheRunIdToo() {
		SettlementService settlement = mock(SettlementService.class);
		when(settlement.settleDueDays(5)).thenThrow(new IllegalStateException("test failure"));

		new SettlementJob(settlement, new SettlementProperties()).run();

		assertThat(lines.lines).extracting(Line::message).contains("The settlement run failed");
		assertOneRunId("settlement-");
	}

	@Test
	void theReconciliationJobLogsUnderOneRunId() {
		TenantRepository tenants = mock(TenantRepository.class);
		when(tenants.findAll()).thenReturn(List.of());

		new ReconciliationJob(mock(ReconciliationService.class), tenants).run();

		assertThat(lines.lines).extracting(Line::message)
				.contains("Reconciliation checked 0 tenants: 0 mismatches, 0 could not be checked");
		assertOneRunId("reconciliation-");
	}

	@Test
	void theOutboxRelayJobLogsUnderOneRunId() {
		OutboxRelay relay = mock(OutboxRelay.class);
		when(relay.relayBatch(100)).thenThrow(new IllegalStateException("test failure"));

		new OutboxRelayJob(relay, 100, new FaultStore(Duration.ofMinutes(5))).run();

		assertThat(lines.lines).extracting(Line::message).contains("The outbox relay run failed, it will try again");
		assertOneRunId("outbox-relay-");
	}

	@Test
	void theHoldSweepLogsUnderOneRunId() {
		SeatHoldRepository holds = mock(SeatHoldRepository.class);
		HoldExpiryService expiry = mock(HoldExpiryService.class);
		SeatHold overdue = new SeatHold(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), Instant.now());
		when(holds.findByStatusAndExpiresAtBefore(any(HoldStatus.class), any(Instant.class)))
				.thenReturn(List.of(overdue));
		doThrow(new IllegalStateException("test failure")).when(expiry).expire(any());

		new HoldExpirySweeper(holds, expiry, mock(SeatClaimer.class)).sweep();

		assertThat(lines.lines).extracting(Line::message).anyMatch(m -> m.startsWith("Could not expire hold"));
		assertOneRunId("hold-sweep-");
	}

	/** At least one line was logged by the job, all of them under the same id that starts with the prefix, and none is left over. */
	private void assertOneRunId(String prefix) {
		assertThat(lines.lines).isNotEmpty();
		String id = lines.lines.get(0).correlationId();
		assertThat(id).startsWith(prefix).matches(SAFE_ID);
		assertThat(lines.lines).extracting(Line::correlationId).containsOnly(id);
		assertThat(MDC.get(KEY)).isNull();
	}
}
