package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeDispatcher;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeRecovery;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeStage;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcEventInbox;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxTaskLease;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcOwnedInbox;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.ListenGroupSnapshots;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.WaitingStep;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Reconciler;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.ResumeGate;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StaleVersionException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CancelledCheckpointException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Brings a recorded decision to the workflow that waits for it (WP-106, docs/human-tasks.md, section 8). The workflow goes
 * on with the outcome, once, also when it is tried again after a failure or a restart. A rejection stops the workflow
 * instead, unless the approved step says that the definition handles it.
 *
 * <p>What it works with is retained and was authorized when it was recorded. It is not called by a person.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class HumanDecisionDelivery {

    /**
     * How long one attempt owns the waiting step. It has to last until the checkpoint is over, so it is the longest one
     * the inbox gives, and every attempt needs a new one: the caller waits this long after an attempt that failed.
     */
    static final Duration LEASE = Duration.ofSeconds(30);

    /** What one look at a recorded decision led to. */
    enum Progress {
        /** Nothing is left to do for the step. */
        DONE,
        /** The workflow may not go on now, or somebody else is changing it. */
        WORKFLOW_HELD,
        /** An earlier attempt still owns the step, usually one of a process that crashed. That ends within {@link #LEASE}. */
        STEP_HELD
    }

    /** What the instance's history says about a workflow that a rejection stopped. */
    static final String REJECTED = "human.task.rejected";

    private static final Logger LOG = Logger.getLogger(HumanDecisionDelivery.class);

    private final HumanTaskLifecycle tasks;
    private final HumanTaskTelemetry telemetry;
    private final InstanceStore instances;
    private final Reconciler reconciler;
    private final ResumeGate gate;
    private final JdbcInboxTaskLease leases;
    private final HumanWakeRecovery recovery;
    private final HumanWakeDispatcher dispatcher;
    private final Clock clock = Clock.systemUTC();
    private final String owner = "human-" + UlidGenerator.shared().next().value();

    @Inject
    public HumanDecisionDelivery(DataSource dataSource, HumanTaskLifecycle tasks, HumanTaskTelemetry telemetry,
                                 InstanceStore instances, Reconciler reconciler, ResumeGate gate, JdbcEventInbox inbox,
                                 JdbcOwnedInbox owned, JdbcInboxTaskLease leases) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.instances = Objects.requireNonNull(instances, "instances");
        this.reconciler = Objects.requireNonNull(reconciler, "reconciler");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.leases = Objects.requireNonNull(leases, "leases");
        this.recovery = new HumanWakeRecovery(dataSource);
        this.dispatcher = new HumanWakeDispatcher(new HumanWakeStage(dataSource, inbox, owned, clock), owned, leases, 1);
    }

    /**
     * Delivers a decision to the step that waits for it.
     *
     * @throws RuntimeException the attempt failed; the next one is possible after {@link #LEASE}
     */
    Progress deliver(WaitingStep step, ListenGroupSnapshots.Prepared listen, String tenant, Ulid decisionId) {
        HumanWakeRecovery.Retained retained = recovery.load(tenant, decisionId).orElseThrow();
        HumanDecision decision = retained.decision();
        InboxWait wait = retained.waitProfile();
        if (retained.state() == HumanWakeRecovery.State.CHECKPOINTED
                || retained.state() == HumanWakeRecovery.State.ACKNOWLEDGED) {
            return Progress.DONE;
        }
        boolean over = retained.state() == HumanWakeRecovery.State.TERMINAL || step.isTooLate();
        // A rejection always has an effect: one that can no longer reach the workflow stops it.
        if (decision.outcome() == HumanDecision.Outcome.REJECT && (over || tasks.stopsOnRejection(wait))) {
            return telemetry.observe("stop", HumanDecisionDelivery::outcome, () -> stop(decision, wait));
        }
        if (over) {
            WorkflowLog.about(wait.instanceId(), wait.taskPosition(),
                    () -> LOG.warnf("the approval of human task %s cannot reach its workflow any more: the wait has ended",
                            decision.taskId().value()));
            return Progress.DONE;
        }
        return telemetry.observe("wake", HumanDecisionDelivery::outcome, () -> wake(step, listen, decision, wait));
    }

    private Progress wake(WaitingStep step, ListenGroupSnapshots.Prepared listen, HumanDecision decision,
                         InboxWait wait) {
        ResumeGate.Decision authority = gate.check(instance(wait));
        if (!authority.proceeds()) {
            LOG.debugf("the workflow of human task %s may not go on now: %s", decision.taskId().value(),
                    authority.reason());
            return Progress.WORKFLOW_HELD;
        }
        Optional<JdbcInboxTaskLease.Lease> lease = leases.acquire(wait.task(), owner, LEASE);
        if (lease.isEmpty()) {
            return Progress.STEP_HELD;
        }
        try {
            HumanWakeDispatcher.Result result = dispatcher.dispatch(decision, wait, lease.get().claim(), listen.group(),
                    listen.snapshot(), step);
            if (result != HumanWakeDispatcher.Result.DISPATCHED) {
                throw new IllegalStateException("the inbox did not release the decision: " + result);
            }
            return Progress.DONE;
        } catch (CancelledCheckpointException cancelled) {
            return Progress.WORKFLOW_HELD; // The engine leaves the step soon.
        }
    }

    /** As an operator's cancel: the registry first, then the engine, which the reconciler asks again if needed. */
    private Progress stop(HumanDecision decision, InboxWait wait) {
        InstanceRecord row = instance(wait);
        if (row.status().isTerminal()) {
            return Progress.DONE;
        }
        if (row.status() != InstanceStatus.CANCEL_REQUESTED) {
            try {
                row = instances.replace(row.successor(clock.instant().truncatedTo(ChronoUnit.MICROS),
                        InstanceStatus.CANCEL_REQUESTED, row.engineInstanceId(), row.startAttempts(), row.lastError(),
                        row.waitDeadline()), row.version(), REJECTED, decision.actor());
            } catch (StaleVersionException changed) {
                return Progress.WORKFLOW_HELD;
            }
        }
        return reconciler.recover(row.tenant(), row.id().value()).count("busy") == 0 ? Progress.DONE
                : Progress.WORKFLOW_HELD;
    }

    private InstanceRecord instance(InboxWait wait) {
        return instances.find(wait.tenant(), wait.instanceId()).orElseThrow();
    }

    private static String outcome(Progress progress) {
        return progress == Progress.DONE ? "recorded" : "unchanged";
    }
}
