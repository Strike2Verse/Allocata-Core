package com.allocata.core.reconciliation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.allocata.core.logging.LogContext;
import com.allocata.core.tenant.Tenant;
import com.allocata.core.tenant.TenantRepository;

/**
 * Checks every tenant against its ledger, on a schedule, and logs what it finds. It only reads and logs, so it
 * is safe to run twice, to miss some runs, and to run in more than one app instance.
 *
 * <p>Each difference is one WARN line with the tenant id, the name of the check, the subject id (if the
 * difference is about one charge, settlement or order) and the two amounts in cents. No name, no email.
 * Each run ends with one summary line. One tenant that cannot be checked is logged and skipped: it does not
 * stop the others.
 */
@Component
public class ReconciliationJob {

	private static final Logger log = LoggerFactory.getLogger(ReconciliationJob.class);

	private final ReconciliationService reconciliation;
	private final TenantRepository tenants;

	public ReconciliationJob(ReconciliationService reconciliation, TenantRepository tenants) {
		this.reconciliation = reconciliation;
		this.tenants = tenants;
	}

	/** What one run did. */
	public record Run(int tenants, int mismatches, int failed) {
	}

	/** The wait is counted from the end of one run to the start of the next, so runs never overlap. */
	@Scheduled(fixedDelayString = "${allocata.reconciliation.delay:1h}",
			initialDelayString = "${allocata.reconciliation.initial-delay:1m}")
	public void run() {
		// Every log line of this run shows the same run id.
		try (LogContext.Run ignored = LogContext.startRun("reconciliation")) {
			try {
				checkAll();
			}
			catch (RuntimeException e) {
				// For example the list of tenants could not be read. The next run tries again.
				log.warn("The reconciliation run failed", e);
			}
		}
	}

	/** Checks every tenant, one after the other, and logs the result. */
	Run checkAll() {
		int checked = 0;
		int mismatches = 0;
		int failed = 0;
		for (Tenant tenant : tenants.findAll()) {
			try {
				ReconciliationReport report = reconciliation.check(tenant.getId());
				for (Mismatch m : report.mismatches()) {
					log.warn("Reconciliation mismatch: tenant={} check={} subject={} expected={} actual={}",
							report.tenantId(), m.check(), m.subjectId(), m.expected(), m.actual());
				}
				mismatches += report.mismatches().size();
				checked++;
			}
			catch (RuntimeException e) {
				failed++;
				log.warn("Reconciliation could not check tenant={}", tenant.getId(), e);
			}
		}
		log.info("Reconciliation checked {} tenants: {} mismatches, {} could not be checked", checked, mismatches,
				failed);
		return new Run(checked, mismatches, failed);
	}
}
