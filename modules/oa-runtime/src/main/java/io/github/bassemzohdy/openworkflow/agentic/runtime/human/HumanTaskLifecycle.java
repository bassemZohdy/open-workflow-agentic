package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.RegisteredWaits;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskTransition.Kind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * What the platform itself does with human tasks: it opens the one that a workflow wait needs, escalates those that nobody
 * decided in time, and closes those that ended (WP-106 and WP-109, docs/human-tasks.md). It has no endpoint. Getting a task
 * from the platform gives nobody permission to act on it.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class HumanTaskLifecycle {

    /** Who the history and the audit trail name for the platform's own changes. */
    static final Subject PLATFORM = new Subject(SubjectKind.SERVICE, "agentic-human-tasks");
    static final int BATCH = 100;
    static final int MAX_BATCHES = 20;
    /** The time between a task's due time and the end of its wait, in which a last decision reaches the workflow. */
    static final Duration DELIVERY = Duration.ofMinutes(1);

    private static final Logger LOG = Logger.getLogger(HumanTaskLifecycle.class);
    private static final String ROUTE_PREFIX = "human:";

    private final DataSource dataSource;
    private final HumanTaskTelemetry telemetry;
    private final Clock clock;
    private final HumanTaskSteps steps;
    private final HumanTaskStore store = new HumanTaskStore();

    @Inject
    public HumanTaskLifecycle(DataSource dataSource, HumanTaskSettings settings, HumanTaskTelemetry telemetry) {
        this(dataSource, settings, telemetry, Clock.systemUTC());
    }

    public HumanTaskLifecycle(DataSource dataSource, HumanTaskSettings settings, HumanTaskTelemetry telemetry,
                              Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.steps = HumanTaskSteps.of(settings);
    }

    /**
     * Opens the approved human task of a workflow wait and registers the wait with it. The initiator and the agent come
     * from the instance's own records, everything else from the approved step. A listen occurrence has one task and one
     * wait for good: opening it again, also from a restarted listener, returns that task and registers nothing.
     *
     * @throws HumanTaskException {@code DENIED} when no step is approved for the wait, {@code CONFLICT} when the instance
     *                            does not run or the wait has ended, {@code UNAVAILABLE} when the result is not confirmed
     */
    public RetainedHumanTask open(InboxWait wait) {
        return telemetry.observe("open", task -> "recorded", () -> {
            Ulid id = taskOf(wait);
            HumanTaskSteps.Step step = steps.find(wait).orElseThrow(() -> new HumanTaskException(Reason.DENIED,
                    "no human step is approved for this workflow wait"));
            return HumanTaskStore.write(dataSource, connection -> open(connection, wait, id, step));
        });
    }

    private RetainedHumanTask open(Connection connection, InboxWait wait, Ulid id, HumanTaskSteps.Step step)
            throws SQLException {
        // The instance lock makes concurrent openings of one occurrence take turns.
        HumanTaskStore.Origin origin = store.lockOrigin(connection, wait.tenant(), wait.instanceId())
                .orElseThrow(() -> new HumanTaskException(Reason.CONFLICT, "the workflow instance is not known"));
        Optional<RetainedHumanTask> existing = store.byOccurrence(connection, wait.tenant(), wait.instanceId(),
                wait.task().digest());
        if (existing.isPresent()) {
            return existing.get();
        }
        Instant deadline = register(connection, wait);
        Instant now = now();
        Instant due = due(now, step.dueIn(), deadline);
        if (step.escalateAfter() != null && !now.plus(step.escalateAfter()).isBefore(due)) {
            WorkflowLog.about(wait.instanceId(), wait.taskPosition(),
                    () -> LOG.warnf("human task %s is due before it would be escalated: the wait of its step is too short", id.value()));
        }
        RetainedHumanTask task = new RetainedHumanTask(wait.tenant(), id, wait.instanceId(), wait.key(),
                wait.task().digest(), 0, HumanTaskStatus.OPEN, step.title(), step.instructions(), origin.initiator(),
                origin.agent(), null, step.riskTier(), step.separation(), step.policy(), step.escalationPath(), 0,
                step.escalateAfter(), now, now, due);
        if (step.assignee() != null) {
            if (store.mayHold(connection, task, step.assignee())) {
                task = task.heldBy(step.assignee());
            } else {
                WorkflowLog.about(wait.instanceId(), wait.taskPosition(),
                        () -> LOG.warnf("human task %s stays open: the person configured for its step may not hold it", id.value()));
            }
        }
        store.insert(connection, task);
        store.record(connection, new HumanTaskTransition(task.tenant(), task.id(), task.version(), Kind.OPENED, null,
                task.status(), null, task.assignee(), task.escalationLevel(), PLATFORM, null, null, null, null,
                UlidGenerator.shared().next(), now), task.instanceId());
        return task;
    }

    /** @return the deadline of the wait */
    private static Instant register(Connection connection, InboxWait wait) throws SQLException {
        try {
            RegisteredWaits.register(connection, wait);
        } catch (IllegalStateException ended) {
            throw new HumanTaskException(Reason.CONFLICT, "the workflow does not wait for this", ended);
        }
        return RegisteredWaits.lockLive(connection, wait.tenant(), wait.instanceId(), wait.key())
                .filter(live -> live.profile().equals(wait)).orElseThrow(() -> new HumanTaskException(Reason.CONFLICT,
                        "the workflow wait has ended")).deadline();
    }

    /** The step's time, or a short wait's end before it: a tenth of the wait earlier, at most {@link #DELIVERY}. */
    private static Instant due(Instant now, Duration dueIn, Instant deadline) {
        Duration delivery = Duration.between(now, deadline).dividedBy(10);
        Instant last = deadline.minus(delivery.compareTo(DELIVERY) < 0 ? delivery : DELIVERY);
        Instant due = now.plus(dueIn);
        return (due.isBefore(last) ? due : last).truncatedTo(ChronoUnit.MICROS);
    }

    /** Whether a rejection ends the workflow. It does unless the step approved now says that the definition handles it. */
    boolean stopsOnRejection(InboxWait wait) {
        return steps.find(wait).map(step -> step.onRejection() == HumanTaskSettings.Rejection.STOP).orElse(true);
    }

    /** The decisions recorded for these tasks. A task without one is not in the result. */
    Map<HumanTaskStore.TaskKey, Ulid> decisions(Collection<HumanTaskStore.TaskKey> tasks) {
        return HumanTaskStore.read(dataSource, connection -> store.decisions(connection, tasks));
    }

    /**
     * Closes the tasks that ended by themselves: EXPIRED after the due time, CANCELLED when the workflow no longer waits.
     * Neither wakes a workflow. A task that cannot be closed now stays unusable and is tried again by the next sweep.
     *
     * @return how many tasks were closed
     */
    public int closeEnded() {
        return sweep("close", "closed", store::ended, this::close);
    }

    /**
     * Gives the tasks that somebody has had for too long to the next person on their approved path. Everyone who gets a task
     * has the full time again, but never longer than until the due time. A task goes one step further only, however late this
     * is. When nobody is left on the path, it stays where it is.
     *
     * @return how many tasks were escalated
     */
    public int escalateUndecided() {
        return sweep("auto_escalate", "escalated", store::undecided, this::escalate);
    }

    /** Finds the next tasks that need a change, after this one. */
    private interface Search {
        List<HumanTaskStore.TaskKey> after(Connection connection, HumanTaskStore.TaskKey last, int limit)
                throws SQLException;
    }

    /** Changes one task whose rows are locked, or finds that it does not need this any more. */
    private interface Change {
        boolean of(Connection connection, RetainedHumanTask task, Optional<HumanTaskStatus> end) throws SQLException;
    }

    /** One change in each transaction. A task that cannot be changed does not keep the others from it. */
    private int sweep(String action, String done, Search search, Change change) {
        int changed = 0;
        HumanTaskStore.TaskKey last = null;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            HumanTaskStore.TaskKey after = last;
            List<HumanTaskStore.TaskKey> found = HumanTaskStore.read(dataSource,
                    connection -> search.after(connection, after, BATCH));
            for (HumanTaskStore.TaskKey task : found) {
                try {
                    changed += telemetry.observe(action, recorded -> recorded ? "recorded" : "unchanged",
                            () -> HumanTaskStore.write(dataSource, connection -> locked(connection, task, change))) ? 1 : 0;
                } catch (HumanTaskException failed) {
                    LOG.warnf(failed, "human task %s could not be %s; the next sweep tries again", task.task().value(), done);
                }
            }
            if (found.size() < BATCH) {
                break;
            }
            last = found.getLast();
        }
        return changed;
    }

    private boolean locked(Connection connection, HumanTaskStore.TaskKey key, Change change) throws SQLException {
        RetainedHumanTask seen = store.find(connection, key.tenant(), key.task()).orElseThrow();
        // The wait of a task never changes, so it can be locked first, in the inbox order.
        Optional<HumanTaskStatus> end = store.endOf(connection, seen);
        RetainedHumanTask task = store.lock(connection, key.tenant(), key.task()).orElseThrow();
        return task.active() && change.of(connection, task, end);
    }

    private boolean close(Connection connection, RetainedHumanTask task, Optional<HumanTaskStatus> end)
            throws SQLException {
        return end.isPresent() && advance(connection, task,
                end.get() == HumanTaskStatus.EXPIRED ? Kind.EXPIRED : Kind.CANCELLED, end.get(), task.assignee(),
                task.escalationLevel());
    }

    private boolean escalate(Connection connection, RetainedHumanTask task, Optional<HumanTaskStatus> end)
            throws SQLException {
        Instant at = task.escalatesAt();
        if (end.isPresent() || at == null || !store.passed(connection, at)) {
            return false;
        }
        Optional<HumanTaskStore.Escalation> next = store.escalation(connection, task);
        return next.isPresent() && advance(connection, task, Kind.ESCALATED, HumanTaskStatus.IN_PROGRESS,
                next.get().person(), next.get().level());
    }

    private boolean advance(Connection connection, RetainedHumanTask task, Kind kind, HumanTaskStatus to, Subject assignee,
                            int level) throws SQLException {
        HumanTaskTransition next = new HumanTaskTransition(task.tenant(), task.id(), task.version() + 1, kind,
                task.status(), to, task.assignee(), assignee, level, PLATFORM, null, null, null, null,
                UlidGenerator.shared().next(), now());
        if (!store.advance(connection, task, next)) {
            return false;
        }
        store.record(connection, next, task.instanceId());
        return true;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** The task id that the wait's route names. The route is what later ties a decision to this wait. */
    private static Ulid taskOf(InboxWait wait) {
        Objects.requireNonNull(wait, "wait");
        try {
            if (HumanDecisionWake.TYPE.equals(wait.eventType()) && wait.route().startsWith(ROUTE_PREFIX)) {
                return Ulid.parse(wait.route().substring(ROUTE_PREFIX.length()));
            }
        } catch (IllegalArgumentException notATask) {
            // refused below
        }
        throw new HumanTaskException(Reason.INVALID, "the wait is not for a human decision");
    }
}
