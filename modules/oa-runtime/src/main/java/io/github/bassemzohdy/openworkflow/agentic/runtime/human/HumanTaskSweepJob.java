package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Periodic sweep that closes human tasks that are overdue or that no workflow waits for. It runs as a db-scheduler job
 * (one run per schedule across replicas). Such a task cannot be decided whether or not the sweep has run, so a late or
 * failed sweep only leaves it visible for longer.
 */
@ApplicationScoped
public class HumanTaskSweepJob {

    private static final Logger LOG = Logger.getLogger(HumanTaskSweepJob.class);

    @Inject
    HumanTaskLifecycle tasks;

    @Scheduled(cron = "{agentic.human.sweep-cron}", identity = "human-task-sweep",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public void sweep() {
        try {
            LOG.debugf("human task sweep closed %d tasks", tasks.closeEnded());
        } catch (RuntimeException e) {
            LOG.warnf(e, "human task sweep failed; ended tasks stay unusable and are closed by a later run");
        }
    }
}
