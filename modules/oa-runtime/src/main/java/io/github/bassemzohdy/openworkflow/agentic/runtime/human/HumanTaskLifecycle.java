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
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * What the platform itself does with human tasks: it opens the one that a workflow wait needs, and closes those that
 * ended (WP-106, docs/human-tasks.md). It has no endpoint. Opening a task gives nobody permission to act on it.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class HumanTaskLifecycle {

    /** Who the history and the audit trail name for the platform's own changes. */
    static final Subject PLATFORM = new Subject(SubjectKind.SERVICE, "agentic-human-tasks");
    static final int BATCH = 100;
    static final int MAX_BATCHES = 20;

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
     * Opens the approved human task of a registered wait. The initiator and the agent come from the instance's own
     * records, everything else from the approved step. A listen occurrence has one task for good: opening it again, also
     * from the new wait that a restarted listener registers, returns that task.
     *
     * @throws HumanTaskException {@code DENIED} when no step is approved for the wait, {@code CONFLICT} when the wait is
     *                            not registered or ended, {@code UNAVAILABLE} when the result is not confirmed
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
        Optional<RegisteredWaits.Live> live = RegisteredWaits.lockLive(connection, wait.tenant(), wait.instanceId(),
                wait.key());
        Optional<RetainedHumanTask> existing = store.byOccurrence(connection, wait.tenant(), wait.instanceId(),
                wait.task().digest());
        if (existing.isPresent()) {
            return existing.get();
        }
        Instant deadline = live.filter(found -> found.profile().equals(wait)).orElseThrow(() -> new HumanTaskException(
                Reason.CONFLICT, "the workflow wait is not registered or has ended")).deadline();
        HumanTaskStore.Origin origin = store.origin(connection, wait.tenant(), wait.instanceId())
                .orElseThrow(() -> new HumanTaskException(Reason.CONFLICT, "the workflow instance is not known"));
        Instant now = now();
        Instant due = now.plus(step.dueIn()).truncatedTo(ChronoUnit.MICROS);
        RetainedHumanTask task = new RetainedHumanTask(wait.tenant(), id, wait.instanceId(), wait.key(),
                wait.task().digest(), 0, HumanTaskStatus.OPEN, step.title(), step.instructions(), origin.initiator(),
                origin.agent(), null, step.riskTier(), step.separation(), step.policy(), step.escalationPath(), 0, now,
                due.isBefore(deadline) ? due : deadline);
        if (step.assignee() != null) {
            if (store.mayHold(connection, task, step.assignee())) {
                task = task.heldBy(step.assignee());
            } else {
                LOG.warnf("human task %s stays open: the person configured for its step may not hold it", id.value());
            }
        }
        store.insert(connection, task);
        store.record(connection, transition(task, task.version(), Kind.OPENED, null, task.status(), null), task.instanceId());
        return task;
    }

    /**
     * Closes the tasks that ended by themselves: EXPIRED after the due time, CANCELLED when the workflow no longer waits.
     * Neither wakes a workflow. A task that cannot be closed now stays unusable and is tried again by the next sweep.
     *
     * @return how many tasks were closed
     */
    public int closeEnded() {
        int closed = 0;
        HumanTaskStore.Ended last = null;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            HumanTaskStore.Ended after = last;
            List<HumanTaskStore.Ended> found = HumanTaskStore.read(dataSource,
                    connection -> store.ended(connection, after, BATCH));
            for (HumanTaskStore.Ended ended : found) {
                closed += close(ended) ? 1 : 0;
            }
            if (found.size() < BATCH) {
                break;
            }
            last = found.getLast();
        }
        return closed;
    }

    private boolean close(HumanTaskStore.Ended ended) {
        try {
            return telemetry.observe("close", done -> done ? "recorded" : "unchanged", () -> HumanTaskStore.write(
                    dataSource, connection -> close(connection, ended)));
        } catch (HumanTaskException failed) {
            LOG.warnf(failed, "human task %s could not be closed; the next sweep tries again", ended.task().value());
            return false;
        }
    }

    private boolean close(Connection connection, HumanTaskStore.Ended ended) throws SQLException {
        RetainedHumanTask seen = store.find(connection, ended.tenant(), ended.task()).orElseThrow();
        // The wait of a task never changes, so it can be locked first, in the inbox order.
        Optional<HumanTaskStatus> end = store.endOf(connection, seen);
        RetainedHumanTask task = store.lock(connection, ended.tenant(), ended.task()).orElseThrow();
        if (end.isEmpty() || !task.active()) {
            return false;
        }
        Kind kind = end.get() == HumanTaskStatus.EXPIRED ? Kind.EXPIRED : Kind.CANCELLED;
        HumanTaskTransition next = transition(task, task.version() + 1, kind, task.status(), end.get(), task.assignee());
        if (!store.advance(connection, task, next)) {
            return false;
        }
        store.record(connection, next, task.instanceId());
        return true;
    }

    private HumanTaskTransition transition(RetainedHumanTask task, long version, Kind kind, HumanTaskStatus from,
                                           HumanTaskStatus to, Subject fromAssignee) {
        return new HumanTaskTransition(task.tenant(), task.id(), version, kind, from, to, fromAssignee, task.assignee(),
                task.escalationLevel(), PLATFORM, null, null, null, null, UlidGenerator.shared().next(), now());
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
