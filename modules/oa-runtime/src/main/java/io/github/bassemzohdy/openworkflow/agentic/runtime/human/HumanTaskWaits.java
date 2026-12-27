package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTask;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.GovernedListens;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.ListenGroupSnapshots;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.Retry;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.WaitingLoop;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.WaitingStep;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.WaitingSteps;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskStore.TaskKey;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.LifecycleSettings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.OrderlyStop;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RegistryScan;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.quarkiverse.flow.internal.WorkflowApplicationReadyEvent;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
    /** How often a step is tried again that a crashed process still owns. */
    static final Duration STEP_RETRY = Duration.ofSeconds(5);
    static final Duration LONGEST_WAIT = Duration.ofDays(30);

    private static final Logger LOG = Logger.getLogger(HumanTaskWaits.class);

    /** What this process knows about one waiting step. Only the thread of the passes uses it. */
    private static final class Step {
        private final WaitingStep waiting;
        private final Retry retry = new Retry();
        private ListenGroupSnapshots.Prepared listen;
        private TaskKey task;
        private boolean done;

        private Step(WaitingStep waiting) {
            this.waiting = waiting;
        }

        private boolean isDue() {
            return !done && retry.isDue();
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
    private final WaitingLoop loop;
    private final Map<WaitingStep, Step> steps = new HashMap<>();
    private WaitingSteps waiting;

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
        this.loop = new WaitingLoop("human-task-waits", "connect waiting workflows with their human tasks",
                settings.wakeInterval(), this::pass);
    }

    /** Restored workflows begin to wait only after this event. */
    void start(@Observes WorkflowApplicationReadyEvent ready) {
        if (waiting != null) {
            return;
        }
        if (!(application.get().eventConsumer() instanceof GovernedListens listens)) {
            LOG.error("another component replaced the event consumer of the engine; no workflow can wait for a person");
            return;
        }
        waiting = listens.forPeople();
        loop.start(waiting);
    }

    /** While a checkpoint can still be recorded, see {@link OrderlyStop}. */
    void stop(@Observes ShutdownDelayInitiatedEvent ending) {
        if (!loop.stop()) {
            LOG.warn("a human decision was still being delivered at the end; the next start completes it");
        }
    }

    /** Has the next pass run now. Returns at once and never fails, so every thread can call it. */
    void look() {
        loop.look();
    }

    /** @return when to look again, if a step that was postponed is due before the next regular pass */
    private Optional<Duration> pass() {
        List<WaitingStep> listening = waiting.listening();
        steps.keySet().retainAll(new HashSet<>(listening));
        int opened = 0;
        for (WaitingStep one : listening) {
            Step step = steps.computeIfAbsent(one, Step::new);
            if (!one.isCurrent() && (step.task == null || step.done)) {
                forget(step);
            } else if (step.task == null && step.isDue() && opened++ < OPENINGS) {
                open(step);
            }
        }
        deliver();
        return opened > OPENINGS ? Optional.of(Duration.ZERO) : steps.values().stream()
                .filter(step -> !step.done && step.retry.failures() > 0).map(step -> step.retry.left())
                .min(Comparator.naturalOrder());
    }

    /** The engine left the step, or will do so before a decision could be delivered. Nothing may wake it any more. */
    private void forget(Step step) {
        waiting.release(step.waiting);
        steps.remove(step.waiting);
        if (step.task == null && !step.done && step.retry.failures() == 0 && step.waiting.neverHadTime()) {
            WorkflowLog.aboutEngine(step.waiting.workflow().instanceData().id(), step.waiting.task().position().jsonPointer(),
                    () -> LOG.warnf("%s asked nobody: a step that waits for a person needs a time limit well above "
                            + "agentic.persistence.commit-timeout", step.waiting));
        }
    }

    /** Opens the task of the step, or finds the one it already had before a restart. */
    private void open(Step step) {
        try {
            Optional<InstanceRecord> instance = registry.byEngineInstanceId(step.waiting.workflow().instanceData().id())
                    .flatMap(found -> instances.find(found.tenant(), Ulid.parse(found.id())));
            if (instance.isEmpty()) {
                notYet(step, "the registry does not know this workflow instance");
                return;
            }
            step.listen = listens.prepare(instance.get(), step.waiting.workflow(), step.waiting.task(), Map.of());
            RetainedHumanTask task = tasks.open(wait(step));
            step.task = new TaskKey(task.tenant(), task.id());
            step.retry.reset();
        } catch (StoreUnavailableException down) {
            step.retry.postpone(Retry.FIRST);
            throw down;
        } catch (HumanTaskException refused) {
            switch (refused.reason()) {
                case DENIED -> {
                    step.done = true;
                    WorkflowLog.aboutEngine(step.waiting.workflow().instanceData().id(), step.waiting.task().position().jsonPointer(),
                            () -> LOG.warnf("%s waits for a person, but no human step is approved for it; nobody is asked", step.waiting));
                }
                case UNAVAILABLE -> {
                    step.retry.postpone(Retry.FIRST);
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
        Duration left = step.waiting.remaining().map(most -> shorter(most, longest)).orElse(longest);
        return new InboxWait(listen.tenant(), listen.instanceId(), listen.applicationId(), listen.engineInstanceId(),
                listen.namespace(), listen.definition(), listen.version(), listen.taskPosition(), listen.iteration(),
                HumanDecisionWake.route(UlidGenerator.shared().next()), HumanDecisionWake.TYPE,
                step.listen.group().dataFilters().getFirst(), left.truncatedTo(ChronoUnit.MILLIS));
    }

    private void deliver() {
        List<Step> asked = steps.values().stream().filter(step -> step.task != null && step.isDue()).toList();
        for (int from = 0; from < asked.size(); from += BATCH) {
            List<Step> batch = asked.subList(from, Math.min(from + BATCH, asked.size()));
            // A task is due before the engine gives its step up. So a step that ended before this query gets no decision
            // after it. But a rejection from just before the end still has to stop the workflow.
            List<Step> ended = batch.stream().filter(step -> !step.waiting.isCurrent()).toList();
            Map<TaskKey, Ulid> decisions = tasks.decisions(batch.stream().map(step -> step.task).toList());
            ended.stream().filter(step -> !decisions.containsKey(step.task)).forEach(this::forget);
            batch.stream().filter(step -> decisions.containsKey(step.task))
                    .forEach(step -> deliver(step, decisions.get(step.task)));
        }
    }

    private void deliver(Step step, Ulid decision) {
        try {
            switch (delivery.deliver(step.waiting, step.listen, step.task.tenant(), decision)) {
                case DONE -> step.done = true;
                case WORKFLOW_HELD -> notYet(step, "the workflow may not go on now, or somebody else is changing it");
                case STEP_HELD -> {
                    LOG.debugf("%s is still owned by an earlier attempt to deliver its decision", step.waiting);
                    step.retry.postpone(STEP_RETRY);
                }
            }
        } catch (RuntimeException failed) {
            failed(step, "a decision could not be delivered to it", failed);
        }
    }

    /** Something that usually passes soon, for example while the instance is still being started. */
    private void notYet(Step step, String reason) {
        step.retry.postpone(Retry.FIRST);
        if (step.retry.failures() >= 4 && step.retry.isToBeLogged()) {
            WorkflowLog.aboutEngine(step.waiting.workflow().instanceData().id(), step.waiting.task().position().jsonPointer(),
                    () -> LOG.warnf("%s still waits for a person without effect: %s", step.waiting, reason));
        }
    }

    private void failed(Step step, String what, RuntimeException failed) {
        step.retry.postpone(HumanDecisionDelivery.LEASE);
        if (step.retry.isToBeLogged()) {
            WorkflowLog.aboutEngine(step.waiting.workflow().instanceData().id(), step.waiting.task().position().jsonPointer(),
                    () -> LOG.warnf(failed, "%s: %s; trying again", step.waiting, what));
        }
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }
}
