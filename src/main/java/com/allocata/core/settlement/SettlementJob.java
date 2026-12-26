package com.allocata.core.settlement;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.allocata.core.logging.LogContext;

/**
 * Settles every day that is over, on a schedule. Each run does what {@link SettlementService#settleDueDays}
 * does, so it is safe to run twice, to miss some runs, and to run in more than one app instance.
 *
 * <p>It logs how many days were settled and how many failed, and nothing else: no tenant, no amount.
 */
@Component
public class SettlementJob {

	private static final Logger log = LoggerFactory.getLogger(SettlementJob.class);

	private final SettlementService settlement;
	private final SettlementProperties settings;

	public SettlementJob(SettlementService settlement, SettlementProperties settings) {
		this.settlement = settlement;
		this.settings = settings;
	}

	/** The wait is counted from the end of one run to the start of the next, so runs never overlap. */
	@Scheduled(fixedDelayString = "${allocata.settlement.delay:1h}",
			initialDelayString = "${allocata.settlement.initial-delay:30s}")
	public void run() {
		// Every log line of this run shows the same run id.
		try (LogContext.Run ignored = LogContext.startRun("settlement")) {
			try {
				SettlementService.Run run = settlement.settleDueDays(settings.getFeePercent());
				if (run.settled() > 0 || run.failed() > 0) {
					log.info("Settled {} days, {} failed", run.settled(), run.failed());
				}
				else {
					log.debug("No day to settle");
				}
			}
			catch (RuntimeException e) {
				// The next run tries again.
				log.warn("The settlement run failed", e);
			}
		}
	}
}
