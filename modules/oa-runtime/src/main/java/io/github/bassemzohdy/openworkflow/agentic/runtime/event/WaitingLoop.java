package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * Serves {@link WaitingSteps} in passes, on one thread of its own: at once when a step begins to wait or somebody asks for a
 * pass, when a step is to be tried again, and regularly for what nobody tells this process.
 */
public final class WaitingLoop {

    private static final Logger LOG = Logger.getLogger(WaitingLoop.class);

    private final String purpose;
    private final Duration interval;
    private final Supplier<Optional<Duration>> pass;
    private final ScheduledThreadPoolExecutor executor;
    private final AtomicBoolean requested = new AtomicBoolean();
    private volatile boolean started;
    private Future<?> again;
    private boolean failing;

    /**
     * @param purpose what the passes are for, to follow "cannot" in the log
     * @param pass    says after which time it is needed again, if that is before the regular one
     */
    public WaitingLoop(String thread, String purpose, Duration interval, Supplier<Optional<Duration>> pass) {
        this.purpose = Objects.requireNonNull(purpose);
        this.interval = Objects.requireNonNull(interval);
        this.pass = Objects.requireNonNull(pass);
        this.executor = new ScheduledThreadPoolExecutor(1, work -> {
            Thread worker = new Thread(work, thread);
            worker.setDaemon(true);
            return worker;
        });
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false); // The end must not wait for the next pass.
        executor.setRemoveOnCancelPolicy(true);
    }

    public void start(WaitingSteps steps) {
        started = true;
        steps.onListen(this::look);
        executor.scheduleWithFixedDelay(this::look, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Has the next pass run now. Returns at once and never fails, so every thread can call it. */
    public void look() {
        if (started && requested.compareAndSet(false, true)) {
            try {
                executor.execute(this::run);
            } catch (RejectedExecutionException stopped) {
                LOG.debug("the application ends; the next start continues");
            }
        }
    }

    private void run() {
        requested.set(false);
        try {
            Optional<Duration> next = pass.get();
            if (again != null) {
                again.cancel(false);
            }
            again = next.isPresent() && !executor.isShutdown()
                    ? executor.schedule(this::look, Math.max(0, next.get().toNanos()), TimeUnit.NANOSECONDS) : null;
            if (failing) {
                failing = false;
                LOG.infof("the platform can %s again", purpose);
            }
        } catch (RuntimeException | Error failed) {
            LOG.logf(failing || executor.isShutdown() ? Logger.Level.DEBUG : Logger.Level.WARN, failed,
                    "the platform cannot %s now; this is tried again every %s", purpose, interval);
            failing = true;
        }
    }

    /**
     * Ends the passes, and lets the present one finish, because interrupting a checkpoint would only leave more to recover.
     *
     * @return false if it did not finish soon
     */
    public boolean stop() {
        executor.shutdown();
        try {
            return executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
