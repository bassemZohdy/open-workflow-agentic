package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.jboss.logging.Logger;

/**
 * Looks for planned times that have come. It runs as a db-scheduler job (one run per moment across replicas). A late or failed
 * run only delays the workflows, and of the times that were missed only the latest one still starts one.
 */
@ApplicationScoped
public class ScheduleJob {

    private static final Logger LOG = Logger.getLogger(ScheduleJob.class);

    private final ScheduledStarts starts;

    ScheduleJob(ScheduledStarts starts) {
        this.starts = starts;
    }

    /** Settings that cannot be used stop the application before it serves anything. */
    void begin(@Observes StartupEvent event) {
        starts.begin();
    }

    @Scheduled(cron = "{agentic.schedule.check-cron}", identity = "workflow-schedule",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void check() {
        try {
            starts.startDue();
        } catch (RuntimeException e) {
            LOG.warnf(e, "the planned times could not be read; the next check looks at them");
        }
    }
}
