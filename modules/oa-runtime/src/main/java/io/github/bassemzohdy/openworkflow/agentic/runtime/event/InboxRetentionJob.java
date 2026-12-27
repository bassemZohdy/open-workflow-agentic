package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Optional;
import java.util.function.IntSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Periodic two-stage retention of the event inbox. Off unless {@code agentic.inbox.retention-sweep-cron} is set to a
 * cron expression. Stage one redacts the payload of expired, unreferenced messages shortly after their retention ended
 * and keeps the row as a tombstone, so duplicate and conflicting redeliveries are still recognised. Stage two deletes
 * the tombstone after {@code agentic.inbox.tombstone-retention} (default 90 days), which is when the duplicate-receipt
 * window finally ends. With {@code agentic.inbox.used-retention}, it also redacts the events that steps have used, so long
 * after the end of their workflow; without it, their content is kept. It runs as a db-scheduler job (one run per schedule across replicas) in bounded batches, so a
 * late or failed sweep only delays space reclamation.
 */
@ApplicationScoped
public class InboxRetentionJob {

    private static final Logger LOG = Logger.getLogger(InboxRetentionJob.class);
    static final int BATCH = 500;
    static final int MAX_BATCHES = 20;
    static final Duration GRACE = Duration.ofMinutes(5);

    @Inject
    JdbcEventInbox inbox;

    @ConfigProperty(name = "agentic.inbox.tombstone-retention", defaultValue = "P90D")
    Duration tombstoneRetention;

    /** Not set: the content of used events is kept for good. */
    @ConfigProperty(name = "agentic.inbox.used-retention")
    Optional<Duration> usedRetention;

    @Scheduled(cron = "{agentic.inbox.retention-sweep-cron:off}", identity = "inbox-retention",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void sweep() {
        try {
            int[] done = sweepOnce();
            LOG.debugf("inbox retention sweep redacted %d payloads, %d of them used, and deleted %d tombstones", done[0] + done[2],
                    done[2], done[1]);
        } catch (RuntimeException e) {
            LOG.warnf(e, "inbox retention sweep failed; expired messages stay unmatchable and are handled by a later run");
        }
    }

    /** Runs all stages in bounded batches; returns how many unused events it redacted, how many it deleted, and how many used ones it redacted. */
    int[] sweepOnce() {
        if (tombstoneRetention == null || tombstoneRetention.compareTo(GRACE) <= 0) {
            throw new IllegalStateException("agentic.inbox.tombstone-retention must be longer than " + GRACE);
        }
        if (usedRetention.isPresent() && usedRetention.get().isNegative()) {
            throw new IllegalStateException("agentic.inbox.used-retention must not be negative");
        }
        return new int[] {inBatches(() -> inbox.redactExpired(GRACE, BATCH)),
                inBatches(() -> inbox.purgeExpired(tombstoneRetention, BATCH)),
                usedRetention.isEmpty() ? 0 : inBatches(() -> inbox.redactUsed(usedRetention.get(), BATCH))};
    }

    private static int inBatches(IntSupplier batch) {
        int done = 0;
        for (int i = 0; i < MAX_BATCHES; i++) {
            int n = batch.getAsInt();
            done += n;
            if (n < BATCH) break;
        }
        return done;
    }
}
