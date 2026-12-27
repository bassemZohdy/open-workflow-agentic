package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.RestoredWorkflowInstance;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.events.EventRegistration;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * A step of a running workflow that listens, and that only the platform can wake. It exists in this process only: after a
 * restart the engine listens again. Holding one is not a lease or an authorization.
 */
public final class WaitingStep {

    /** What the engine gets for one filter of the listen, and gives back when it stops listening. */
    record Registration(WaitingStep step, TypeEventRegistration event) implements EventRegistration {
    }

    private final WaitingSteps owner;
    private final WaitingSteps.Key key;
    private final WorkflowContext workflow;
    private final TaskContext task;
    private final Limit limit;
    private final List<TypeEventRegistration> filters = new ArrayList<>();

    /**
     * The time limit of a step, or the shortest one of the steps around it, by {@link System#nanoTime}.
     *
     * @param wake until when the step can be woken
     * @param end  when the engine gives it up, at the earliest
     */
    record Limit(long wake, long end) {
    }

    /** @param limit null without a time limit */
    WaitingStep(WaitingSteps owner, WaitingSteps.Key key, WorkflowContext workflow, TaskContext task, Limit limit) {
        this.owner = owner;
        this.key = key;
        this.workflow = workflow;
        this.task = task;
        this.limit = limit;
    }

    /** Only while the engine sets up the listen; nobody else sees the step before it has all filters. */
    Registration add(TypeEventRegistration filter) {
        filters.add(filter);
        return new Registration(this, filter);
    }

    WaitingSteps.Key key() {
        return key;
    }

    public WorkflowContext workflow() {
        return workflow;
    }

    public TaskContext task() {
        return task;
    }

    /** One for each filter of the listen, in the order of the definition. */
    List<TypeEventRegistration> filters() {
        return filters;
    }

    /** Whether the engine still waits here, and it is not too late to wake it. */
    public boolean isCurrent() {
        return owner.isCurrent(this);
    }

    /** For how long it can still be woken; empty if neither the listen nor a step around it has a time limit. */
    public Optional<Duration> remaining() {
        return limit == null ? Optional.empty() : Optional.of(Duration.ofNanos(limit.wake() - System.nanoTime()));
    }

    /** Whether its time limit leaves no time to wake it. The workflow goes on without an answer, or soon will. */
    public boolean isTooLate() {
        return limit != null && limit.wake() - System.nanoTime() < 0;
    }

    /** Whether its time limit is too short to wake it at all. After a restart the time can have passed before. */
    public boolean neverHadTime() {
        return isTooLate() && !(workflow.instance() instanceof RestoredWorkflowInstance);
    }

    /** By when the checkpoint has to be over, for a step with a time limit. */
    Optional<InboxCheckpointMarker.TimeLimit> checkpointLimit() {
        if (limit == null) {
            return Optional.empty();
        }
        Instant start = Instant.now().minusNanos(System.nanoTime());
        long half = (limit.end() - limit.wake()) / 2;
        return Optional.of(new InboxCheckpointMarker.TimeLimit(start.plusNanos(limit.wake()).plusNanos(half),
                start.plusNanos(limit.end())));
    }

    /** The engine has stopped listening here, or nobody shall wake the step any more. */
    void release() {
        owner.release(this);
    }

    /** True for the one caller that may run the engine's callbacks now. It must call {@link #end()} afterwards. */
    boolean begin() {
        return owner.begin(this);
    }

    void end() {
        owner.end(this);
    }

    /** The step in the definition, for all runs and instances. */
    String place() {
        return key.position() + " of " + key.namespace() + "/" + key.definition() + " " + key.version();
    }

    @Override
    public String toString() {
        return place() + " (run " + key.iteration() + ", engine instance " + key.engine() + ")";
    }
}
