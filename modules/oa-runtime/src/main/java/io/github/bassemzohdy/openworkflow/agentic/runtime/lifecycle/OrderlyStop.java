package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The normal end of the process, as in each release (docs/lifecycle.md, 9.23). The engine closes its connections to services
 * before the application learns that it stops. A call that this cuts would count as a failure of its step, and the
 * workflow would end as failed.
 *
 * <p>So this comes earlier, while everything still works: no new call begins, those that run get some time for their answer, and
 * after that nothing is recorded any more. The next process goes on as after a crash.
 */
@ApplicationScoped
public class OrderlyStop {

    private static final Logger LOG = Logger.getLogger(OrderlyStop.class);
    private static final long LOOK_MILLIS = 20;
    /** An answer needs a moment until its checkpoint begins. */
    private static final int QUIET_LOOKS = 10;

    private final PersistenceCommitGate checkpoints;
    private final IntSupplier calls;
    private final Duration patience;
    private volatile boolean stopping;
    private volatile boolean over;

    @Inject
    public OrderlyStop(PersistenceCommitGate checkpoints, @Any Instance<RunningCalls> calls,
                       @ConfigProperty(name = "agentic.lifecycle.stop-patience", defaultValue = "PT10S") Duration patience) {
        this(checkpoints, () -> calls.stream().mapToInt(RunningCalls::running).sum(), patience);
    }

    OrderlyStop(PersistenceCommitGate checkpoints, IntSupplier calls, Duration patience) {
        if (patience.isNegative() || patience.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("agentic.lifecycle.stop-patience must be between zero and five minutes");
        }
        this.checkpoints = checkpoints;
        this.calls = calls;
        this.patience = patience;
    }

    /** For the container's proxy. */
    protected OrderlyStop() {
        checkpoints = null;
        calls = null;
        patience = null;
    }

    /** From now on no step asks a service any more. */
    public boolean isStopping() {
        return stopping;
    }

    /** From now on nothing is recorded, and a call without an answer says nothing about its service. */
    public boolean isOver() {
        return over;
    }

    /** After the loops that hand over events and decisions have ended. */
    void stop(@Observes @Priority(Integer.MAX_VALUE) ShutdownDelayInitiatedEvent begins) {
        stop();
    }

    void stop() {
        stopping = true;
        try {
            int running = calls.getAsInt();
            if (running > 0) {
                LOG.infof("the process stops; %d calls to services have up to %s for their answers", running, patience);
            }
            long end = System.nanoTime() + patience.toNanos();
            for (int quiet = 0; quiet < QUIET_LOOKS && System.nanoTime() - end < 0;) {
                quiet = calls.getAsInt() == 0 && checkpoints.status().inFlight() == 0 ? quiet + 1 : 0;
                TimeUnit.MILLISECONDS.sleep(LOOK_MILLIS);
            }
        } catch (InterruptedException impatient) {
            Thread.currentThread().interrupt();
        } finally {
            over = true;
            checkpoints.close();
        }
        int left = calls.getAsInt();
        if (left > 0) {
            LOG.warnf("the process stops without the answers to %d calls; the next one goes on with these steps", left);
        }
    }
}
