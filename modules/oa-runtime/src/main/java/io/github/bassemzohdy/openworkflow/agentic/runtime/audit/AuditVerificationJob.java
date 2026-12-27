package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import org.jboss.logging.Logger;

/**
 * Periodic verification of every audit chain (M15). Runs as a db-scheduler job (quarkus-db-scheduler implements the
 * Quarkus scheduler), so it runs once per schedule across several instances. The cron expression is set by
 * {@code agentic.audit.verify-cron}. A broken chain is logged at ERROR; the same check is available on demand at
 * {@code POST /audit/verify}.
 */
@ApplicationScoped
public class AuditVerificationJob {

    private static final Logger LOG = Logger.getLogger(AuditVerificationJob.class);

    private static final String METRIC = "agentic.audit.checks";

    @Inject
    ChainVerifier verifier;

    @Inject
    MeterRegistry metrics;

    /** Counts from zero. It also creates the verifier, which refuses a directory for the kept heads that cannot be used. */
    void begin(@Observes StartupEvent start) {
        List.of("intact", "broken", "failed").forEach(outcome -> metrics.counter(METRIC, "outcome", outcome));
    }

    @Scheduled(cron = "{agentic.audit.verify-cron}", identity = "audit-chain-verification",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void verifyAllChains() {
        List<ChainReport> reports;
        try {
            reports = verifier.verifyAllAndKeepHeads(Instant.now());
        } catch (RuntimeException failure) {
            metrics.counter(METRIC, "outcome", "failed").increment();
            throw failure;
        }
        for (ChainReport report : reports) {
            metrics.counter(METRIC, "outcome", report.intact() ? "intact" : "broken").increment();
            if (!report.intact()) {
                LOG.errorf("audit chain %s is broken at sequence %d: %s", report.chainId(),
                        report.firstBrokenSequence(), report.reason());
            }
        }
        LOG.debugf("audit verification checked %d chains", reports.size());
    }
}
