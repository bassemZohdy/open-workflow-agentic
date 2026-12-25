package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.cloudevents.CloudEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTask;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTaskClaim;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.ResumeGate;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CancelledCheckpointException;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * Lets a workflow go on with the events that its waiting step took ({@link TakenEvents}). They have their effect once, also
 * when this is tried again after a failure or a restart: the engine's record of the completed step commits together with the
 * proof that the events are used up.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class EventDelivery {

    /**
     * How long one attempt owns the waiting step. It has to last until the checkpoint is over, so it is the longest one the
     * inbox gives, and every attempt needs a new one: the caller waits this long after an attempt that failed.
     */
    static final Duration LEASE = Duration.ofSeconds(30);

    enum Progress {
        /** The step has got its events. */
        DONE,
        /** The workflow may not go on now. */
        WORKFLOW_HELD,
        /** An earlier attempt still owns the step, usually one of a process that crashed. That ends within {@link #LEASE}. */
        STEP_HELD
    }

    /** A wait that has taken its event, and the filter of the listen to answer with it. */
    record Answer(InboxWait occurrence, TypeEventRegistration filter) {
    }

    private static final Logger LOG = Logger.getLogger(EventDelivery.class);

    private final InstanceStore instances;
    private final ResumeGate gate;
    private final JdbcInboxTaskLease leases;
    private final JdbcOwnedInbox inbox;
    private final EventDeliveryTelemetry telemetry;
    private final String owner = "event-" + UlidGenerator.shared().next().value();

    @Inject
    public EventDelivery(InstanceStore instances, ResumeGate gate, JdbcInboxTaskLease leases, JdbcOwnedInbox inbox,
                         EventDeliveryTelemetry telemetry) {
        this.instances = Objects.requireNonNull(instances, "instances");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.leases = Objects.requireNonNull(leases, "leases");
        this.inbox = Objects.requireNonNull(inbox, "inbox");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
    }

    /**
     * Gives the step its events, in the given order. The workflow goes on when the engine has all that it listens for.
     *
     * @throws RuntimeException the attempt failed; the next one is possible after {@link #LEASE}
     */
    Progress deliver(WaitingStep step, List<Answer> answers) {
        return telemetry.observe(() -> wake(step, answers));
    }

    private Progress wake(WaitingStep step, List<Answer> answers) {
        InboxTask run = answers.getFirst().occurrence().task();
        ResumeGate.Decision authority = gate.check(instances.find(run.tenant(), run.instanceId()).orElseThrow());
        if (!authority.proceeds()) {
            LOG.debugf("%s may not go on now: %s", step, authority.reason());
            return Progress.WORKFLOW_HELD;
        }
        Optional<JdbcInboxTaskLease.Lease> lease = leases.acquire(run, owner, LEASE);
        if (lease.isEmpty()) {
            return Progress.STEP_HELD;
        }
        try {
            wake(step, answers, lease.get().claim());
            return Progress.DONE;
        } catch (CancelledCheckpointException cancelled) {
            return Progress.WORKFLOW_HELD; // The engine leaves the step soon.
        }
    }

    private void wake(WaitingStep step, List<Answer> answers, InboxTaskClaim claim) {
        List<JdbcInboxDispatch.Reserved> reserved = new ArrayList<>();
        List<CloudEvent> events = new ArrayList<>();
        for (Answer answer : answers) {
            JdbcInboxDispatch.Reserved one = inbox.reserve(claim, answer.occurrence())
                    .orElseThrow(() -> new IllegalStateException("the inbox did not release the event"));
            CloudEvent event = StoredCloudEventDecoder.decode(one.receipt());
            EventFilters.requireReadable(answer.filter(), event);
            reserved.add(one);
            events.add(event);
        }
        InboxCheckpointMarker.clear(step.workflow(), step.task());
        reserved.forEach(one -> InboxCheckpointMarker.install(step.workflow(), step.task(), one, claim,
                step.checkpointLimit()));
        leases.requireLive(claim);
        if (!step.begin()) {
            throw new IllegalStateException("the engine does not wait here any more");
        }
        try {
            for (int i = 0; i < events.size(); i++) {
                answers.get(i).filter().consumer().accept(events.get(i));
            }
        } finally {
            step.end();
        }
    }
}
