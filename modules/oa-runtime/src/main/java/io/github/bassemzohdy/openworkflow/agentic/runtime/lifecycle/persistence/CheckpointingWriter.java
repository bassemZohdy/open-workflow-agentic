package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowError;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceWriter;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate.Operation.*;

/** Wraps the actual JPA writer future, preserving SDK persistence/exclusion behavior in the existing customizer. */
public final class CheckpointingWriter implements PersistenceInstanceWriter, EngineRecords {
    private final PersistenceInstanceWriter delegate;
    private final PersistenceCommitGate gate;
    private final CheckpointCommitObserver observer;
    private final CheckpointFinalizer finalizer;

    public CheckpointingWriter(PersistenceInstanceWriter delegate, PersistenceCommitGate gate, CheckpointCommitObserver observer) {
        this(delegate,gate,observer,CheckpointFinalizer.none());
    }
    public CheckpointingWriter(PersistenceInstanceWriter delegate,PersistenceCommitGate gate,CheckpointCommitObserver observer,
                               CheckpointFinalizer finalizer) {
        this.delegate = Objects.requireNonNull(delegate); this.gate = Objects.requireNonNull(gate); this.observer = Objects.requireNonNull(observer);
        this.finalizer=Objects.requireNonNull(finalizer);
    }
    private CompletableFuture<Void> write(PersistenceCommitGate.Operation op, WorkflowContextData workflow, TaskContextData task,
                                          Supplier<CompletableFuture<Void>> action) {
        var definition = workflow.definition().id();
        var checkpoint = new CheckpointCommitObserver.Checkpoint(workflow.instanceData().id(), definition.namespace(),
                definition.name(), definition.version(), task == null ? null : task.position().jsonPointer(), task == null ? 0 : task.iteration());
        return gate.commit(op, () -> {
            var prepared=Objects.requireNonNull(finalizer.prepare(op,workflow,task),"prepared checkpoint finalization");
            return Objects.requireNonNull(action.get(),"actual checkpoint future").thenCompose(
                    __->Objects.requireNonNull(prepared.afterCommit(),"checkpoint finalization future"));
        }, () -> observer.committed(op, checkpoint),
                () -> required(op, workflow, task));
    }

    /**
     * Of a cancelled workflow, only the cleanup counts. When it has ended in another way, its steps do not count any more: one
     * that ends now was given up before, because of a time limit.
     */
    private static boolean required(PersistenceCommitGate.Operation op, WorkflowContextData workflow, TaskContextData task) {
        return switch (workflow.instanceData().status()) {
            case CANCELLED -> op == ABORTED;
            case COMPLETED, FAULTED -> task == null;
            default -> true;
        };
    }
    public CompletableFuture<Void> started(WorkflowContextData w) { return write(STARTED, w, null, () -> delegate.started(w)); }
    public CompletableFuture<Void> completed(WorkflowContextData w) { return write(COMPLETED, w, null, () -> delegate.completed(w)); }
    public CompletableFuture<Void> failed(WorkflowContextData w, Throwable error) { return write(FAILED, w, null, () -> delegate.failed(w, error)); }
    public CompletableFuture<Void> aborted(WorkflowContextData w) { return write(ABORTED, w, null, () -> delegate.aborted(w)); }
    public CompletableFuture<Void> suspended(WorkflowContextData w) { return write(SUSPENDED, w, null, () -> delegate.suspended(w)); }
    public CompletableFuture<Void> resumed(WorkflowContextData w) { return write(RESUMED, w, null, () -> delegate.resumed(w)); }
    public CompletableFuture<Void> taskRetried(WorkflowContextData w, TaskContextData t) { return write(TASK_RETRIED, w, t, () -> delegate.taskRetried(w, t)); }
    public CompletableFuture<Void> taskStarted(WorkflowContextData w, TaskContextData t) { return write(TASK_STARTED, w, t, () -> delegate.taskStarted(w, t)); }
    public CompletableFuture<Void> taskCompleted(WorkflowContextData w, TaskContextData t) { return write(TASK_COMPLETED, w, t, () -> delegate.taskCompleted(w, t)); }
    /** A writer that does not know failures, such as the one for pending cancellations, never gets one. */
    @Override public CompletableFuture<Void> failureHandled(WorkflowContextData w, TaskContextData t, int attempt, WorkflowError error, Instant next) {
        return write(FAILURE_HANDLED, w, t, () -> ((FailureRecords) delegate).failureHandled(w, t, attempt, error, next));
    }
    @Override public CompletableFuture<Void> timeLimitBegins(WorkflowContextData w, TaskContextData t, TimeLimits.Kind kind,
            Instant end) {
        return write(TIME_LIMITED, w, t, () -> ((TimeLimitRecords) delegate).timeLimitBegins(w, t, kind, end));
    }
    @Override public CompletableFuture<Instant> pauseBegins(WorkflowContextData w, TaskContextData t, Instant end) {
        var recorded = new java.util.concurrent.atomic.AtomicReference<Instant>();
        return write(PAUSE_BEGUN, w, t, () -> ((PauseRecords) delegate).pauseBegins(w, t, end).thenAccept(recorded::set))
                .thenApply(__ -> recorded.get());
    }
    public void close() throws Exception { delegate.close(); }
}
