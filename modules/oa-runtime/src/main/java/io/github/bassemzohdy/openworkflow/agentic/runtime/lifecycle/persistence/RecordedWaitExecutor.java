package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.api.types.WaitTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowMutablePosition;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.WorkflowValueResolver;
import io.serverlessworkflow.impl.executors.RegularTaskExecutor;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Runs a {@code wait}. The SDK's executor begins it again after each restart. This one records its end before it waits, and
 * after a restart it waits for the rest.
 */
final class RecordedWaitExecutor extends RegularTaskExecutor<WaitTask> {
    private final WorkflowValueResolver<Duration> duration;
    private final PauseRecords records;

    static final class Builder extends RegularTaskExecutorBuilder<WaitTask, RecordedWaitExecutor> {
        private final WorkflowValueResolver<Duration> duration;
        private final PauseRecords records;

        Builder(WorkflowMutablePosition position, WaitTask task, WorkflowDefinition definition, PauseRecords records) {
            super(position, task, definition);
            this.records = Objects.requireNonNull(records, "records");
            duration = WorkflowUtils.fromTimeoutAfter(application, task.getWait());
        }

        @Override
        protected RecordedWaitExecutor buildInstance() {
            return new RecordedWaitExecutor(this);
        }
    }

    private RecordedWaitExecutor(Builder builder) {
        super(builder);
        duration = builder.duration;
        records = builder.records;
    }

    @Override
    protected CompletableFuture<WorkflowModel> internalExecute(WorkflowContext workflow, TaskContext step) {
        Instant end = Instant.now().plus(duration.apply(workflow, step, step.input()));
        // Recorded first, because the time that the workflow may wait depends on it (EngineStatusSync).
        return records.pauseBegins(workflow, step, end).thenCompose(recorded -> {
            var reported = workflow.instance().status(WorkflowStatus.WAITING);
            long rest = RecordedTryExecutor.millisUntil(recorded, Instant.now());
            return CompletableFuture.supplyAsync(() -> reported, CompletableFuture.delayedExecutor(rest, TimeUnit.MILLISECONDS,
                            workflow.definition().application().executorService()))
                    .thenCompose(report -> report.handle((__, ignored) -> step.output()));
        });
    }
}
