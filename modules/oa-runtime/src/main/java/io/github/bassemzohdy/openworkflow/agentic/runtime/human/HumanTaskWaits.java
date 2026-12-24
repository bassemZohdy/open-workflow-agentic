package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTask;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeRegistrations;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeRegistrations.Handle;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.ListenGroupSnapshots;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskStore.TaskKey;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.LifecycleSettings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RegistryScan;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.quarkiverse.flow.internal.WorkflowApplicationReadyEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jboss.logging.Logger;

/**
 * Connects running workflows with their human tasks (WP-106, docs/human-tasks.md, sections 7 and 8). It opens the task of
 * every step that waits for a human decision, and has a recorded decision delivered to the step.
 *
 * <p>One thread does this for the process, in passes: at once when a step begins to wait or a decision is recorded here,
 * and regularly for decisions that another replica recorded and for what has to be tried again. While no step waits, a
 * pass does nothing. Nothing is lost with the process: tasks and decisions are stored, and a restored workflow waits again.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class HumanTaskWaits {

    static final int BATCH = 1_000;
    /** The most tasks that one pass opens or finds again, so that after a restart the decisions do not wait for all. */
    static final int OPENINGS = 100;
    static final Duration FIRST_RETRY = Duration.ofMillis(100);
    static final Duration LAST_RETRY = Duration.ofSeconds(30);
    /** How often a step is tried again that a crashed process still owns. */
    static final Duration STEP_RETRY = Duration.ofSeconds(5);
    static final Duration LONGEST_WAIT = Duration.ofDays(30);

    private static final Logger LOG = Logger.getLogger(HumanTaskWaits.class);

    /** What this process knows about one waiting step. Only the thread of the passes uses it. */
    private static final class Step {
        private final Handle handle;
        private ListenGroupSnapshots.Prepared listen;
        private TaskKey task;
        private boolean done;
        private int failures;
        private long retryAt;

        private Step(Handle handle) {
            this.handle = handle;
        }

        private boolean due() {
            return !done && (failures == 0 || System.nanoTime() - retryAt >= 0);
        }
    }

    private final HumanTaskLifecycle tasks;
    private final HumanDecisionDelivery delivery;
    private final RegistryScan registry;
    private final InstanceStore instances;
    private final ListenGroupSnapshots listens;
    private final LifecycleSettings lifecycle;
    private final HumanTaskSettings settings;
    private final Instance<WorkflowApplication> application;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean requested = new AtomicBoolean();
    private final Map<Handle, Step> steps = new HashMap<>();
    private volatile HumanWakeRegistrations registrations;
    private Future<?> retry;
    private boolean failing;

    @Inject
    public HumanTaskWaits(HumanTaskLifecycle tasks, HumanDecisionDelivery delivery, RegistryScan registry,
                          InstanceStore instances, ListenGroupSnapshots listens, LifecycleSettings lifecycle,
                          HumanTaskSettings settings, Instance<WorkflowApplication> application) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.instances = Objects.requireNonNull(instances, "instances");
        this.listens = Objects.requireNonNull(listens, "listens");
        this.lifecycle = Objects.requireNonNull(lifecycle, "lifecycle");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.application = Objects.requireNonNull(application, "application");
        this.executor = Executors.newSingleThreadScheduledExecutor(work -> {
            Thread thread = new Thread(work, "human-task-waits");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Restored workflows begin to wait only after this event. */
    void start(@Observes WorkflowApplicationReadyEvent ready) {
        if (registrations != null) {
            return;
        }
        if (!(application.get().eventConsumer() instanceof HumanWakeRegistrations found)) {
            LOG.error("another component replaced the event consumer of the engine; no workflow can wait for a person");
            return;
        }
        registrations = found;
        found.onListen(this::look);
        executor.scheduleWithFixedDelay(this::look, 0, settings.wakeInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Lets a delivery finish, because interrupting its checkpoint would only leave more to recover. */
    void stop(@Observes ShutdownEvent ending) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("a human decision was still being delivered at the end; the next start completes it");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Has the next pass run now. Returns at once and never fails, so every thread can call it. */
    void look() {
        if (registrations != null && requested.compareAndSet(false, true)) {
            try {
                executor.execute(this::pass);
            } catch (RejectedExecutionException stopped) {
                LOG.debug("the application ends; the next start continues");
            }
        }
    }

    private void pass() {
        requested.set(false);
        try {
            List<Handle> waiting = registrations.listening();
            steps.keySet().retainAll(new HashSet<>(waiting));
            int opened = 0;
            for (Handle handle : waiting) {
                Step step = steps.computeIfAbsent(handle, Step::new);
                if (!handle.isCurrent() && (step.task == null || step.done)) {
                    forget(step);
                } else if (step.task == null && step.due() && opened++ < OPENINGS) {
                    open(step);
                }
            }
            if (opened > OPENINGS) {
                look();
            }
            deliver();
            lookAgain();
            if (failing) {
                failing = false;
                LOG.info("waiting workflows are connected with their human tasks again");
            }
        } catch (RuntimeException | Error failed) {
            LOG.logf(failing || executor.isShutdown() ? Logger.Level.DEBUG : Logger.Level.WARN, failed,
                    "waiting workflows cannot be connected with their human tasks now; this is tried again every %s",
                    settings.wakeInterval());
            failing = true;
        }
    }

    /** The engine left the step, or will do so before a decision could be delivered. Nothing may wake it any more. */
    private void forget(Step step) {
        registrations.release(step.handle);
        steps.remove(step.handle);
        if (step.task == null && !step.done && step.failures == 0 && step.handle.isTooLate()) {
            LOG.warnf("%s asked nobody: a step that waits for a person needs a time limit well above "
                    + "agentic.persistence.commit-timeout", step.handle);
        }
    }

    /** Opens the task of the step, or finds the one it already had before a restart. */
    private void open(Step step) {
        try {
            Optional<InstanceRecord> instance = registry.byEngineInstanceId(step.handle.workflow().instanceData().id())
                    .flatMap(found -> instances.find(found.tenant(), Ulid.parse(found.id())));
            if (instance.isEmpty()) {
                notYet(step, "the registry does not know this workflow instance");
                return;
            }
            step.listen = listens.prepare(instance.get(), step.handle.workflow(), step.handle.task(), Map.of());
            RetainedHumanTask task = tasks.open(wait(step));
            step.task = new TaskKey(task.tenant(), task.id());
            step.failures = 0;
        } catch (StoreUnavailableException down) {
            postpone(step, FIRST_RETRY);
            throw down;
        } catch (HumanTaskException refused) {
            switch (refused.reason()) {
                case DENIED -> {
                    step.done = true;
                    LOG.warnf("%s waits for a person, but no human step is approved for it; nobody is asked", step.handle);
                }
                case UNAVAILABLE -> {
                    postpone(step, FIRST_RETRY);
                    throw refused;
                }
                default -> notYet(step, refused.getMessage());
            }
        } catch (RuntimeException failed) {
            failed(step, "its human task could not be opened", failed);
        }
    }

    /** A new wait for the step. It ends when the step can no longer be woken, or when the platform ends the instance. */
    private InboxWait wait(Step step) {
        InboxTask listen = step.listen.group().task();
        Duration longest = shorter(lifecycle.waitDeadline, LONGEST_WAIT);
        Duration left = step.handle.remaining().map(most -> shorter(most, longest)).orElse(longest);
        return new InboxWait(listen.tenant(), listen.instanceId(), listen.applicationId(), listen.engineInstanceId(),
                listen.namespace(), listen.definition(), listen.version(), listen.taskPosition(), listen.iteration(),
                HumanDecisionWake.route(UlidGenerator.shared().next()), HumanDecisionWake.TYPE,
                step.listen.group().dataFilters().getFirst(), left.truncatedTo(ChronoUnit.MILLIS));
    }

    private void deliver() {
        List<Step> asked = steps.values().stream().filter(step -> step.task != null && step.due()).toList();
        for (int from = 0; from < asked.size(); from += BATCH) {
            List<Step> batch = asked.subList(from, Math.min(from + BATCH, asked.size()));
            // A task is due before the engine gives its step up. So a step that ended before this query gets no decision
            // after it. But a rejection from just before the end still has to stop the workflow.
            List<Step> ended = batch.stream().filter(step -> !step.handle.isCurrent()).toList();
            Map<TaskKey, Ulid> decisions = tasks.decisions(batch.stream().map(step -> step.task).toList());
            ended.stream().filter(step -> !decisions.containsKey(step.task)).forEach(this::forget);
            batch.stream().filter(step -> decisions.containsKey(step.task))
                    .forEach(step -> deliver(step, decisions.get(step.task)));
        }
    }

    private void deliver(Step step, Ulid decision) {
        try {
            switch (delivery.deliver(step.handle, step.listen, step.task.tenant(), decision)) {
                case DONE -> step.done = true;
                case WORKFLOW_HELD -> notYet(step, "the workflow may not go on now, or somebody else is changing it");
                case STEP_HELD -> {
                    LOG.debugf("%s is still owned by an earlier attempt to deliver its decision", step.handle);
                    postpone(step, STEP_RETRY);
                }
            }
        } catch (RuntimeException failed) {
            failed(step, "a decision could not be delivered to it", failed);
        }
    }

    /** Something that usually passes soon, for example while the instance is still being started. */
    private void notYet(Step step, String reason) {
        postpone(step, FIRST_RETRY);
        if (step.failures >= 4 && Integer.bitCount(step.failures) == 1) {
            LOG.warnf("%s still waits for a person without effect: %s", step.handle, reason);
        }
    }

    private void failed(Step step, String what, RuntimeException failed) {
        postpone(step, HumanDecisionDelivery.LEASE);
        if (Integer.bitCount(step.failures) == 1) {
            LOG.warnf(failed, "%s: %s; trying again", step.handle, what);
        }
    }

    private static void postpone(Step step, Duration atLeast) {
        step.failures++;
        Duration pause = shorter(FIRST_RETRY.multipliedBy(1L << Math.min(step.failures, 10)), LAST_RETRY);
        step.retryAt = System.nanoTime() + (pause.compareTo(atLeast) < 0 ? atLeast : pause).toNanos();
    }

    /** Has the next pass run when the first postponed step is due, if that is before the regular one. */
    private void lookAgain() {
        if (retry != null) {
            retry.cancel(false);
        }
        long now = System.nanoTime();
        OptionalLong next = steps.values().stream().filter(step -> !step.done && step.failures > 0)
                .mapToLong(step -> Math.max(0, step.retryAt - now)).min();
        retry = next.isPresent() && !executor.isShutdown()
                ? executor.schedule(this::look, next.getAsLong(), TimeUnit.NANOSECONDS) : null;
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }
}
