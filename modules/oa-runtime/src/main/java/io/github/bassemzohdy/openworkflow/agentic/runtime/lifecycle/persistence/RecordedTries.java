package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.api.types.Task;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowMutablePosition;
import io.serverlessworkflow.impl.executors.DefaultTaskExecutorFactory;
import io.serverlessworkflow.impl.executors.TaskExecutorBuilder;
import io.serverlessworkflow.impl.executors.TaskExecutorFactory;
import io.serverlessworkflow.impl.lifecycle.TaskRetriedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionCompletableListener;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceHandlers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;

/** Lets the engine record each failure that a workflow handles, the end of each wait, and that of each long time
 * limit (docs/lifecycle.md, section 9.13). */
@ApplicationScoped
@Unremovable
public class RecordedTries implements WorkflowApplicationBuilderCustomizer {

    @Inject
    PersistenceInstanceHandlers handlers;

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        applyTo(builder, (EngineRecords) handlers.writer());
    }

    public static WorkflowApplication.Builder applyTo(WorkflowApplication.Builder builder, EngineRecords records) {
        return builder.withTaskExecutorFactory(factory(records)).withListener(new TimeLimitListener(records));
    }

    /** Runs each {@code try} and each {@code wait} with an executor of its own, and all other steps as before. */
    static TaskExecutorFactory factory(EngineRecords records) {
        TaskExecutorFactory others = ServiceLoader.load(TaskExecutorFactory.class).findFirst()
                .orElseGet(DefaultTaskExecutorFactory::get);
        return (position, task, definition) -> TimeLimits.applyTo(builder(others, position, task, definition, records));
    }

    private static TaskExecutorBuilder<?> builder(TaskExecutorFactory others, WorkflowMutablePosition position, Task task,
            WorkflowDefinition definition, EngineRecords records) {
        if (task.getTryTask() != null) {
            return new RecordedTryExecutor.Builder(position, task.getTryTask(), definition, records);
        }
        return task.getWaitTask() != null
                ? new RecordedWaitExecutor.Builder(position, task.getWaitTask(), definition, records)
                : others.getTaskExecutor(position, task, definition);
    }

    /** Records the time limit of a step before it begins, because nobody would know its end after a restart. */
    private record TimeLimitListener(EngineRecords records) implements WorkflowExecutionCompletableListener {

        @Override
        public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
            return begins(event.workflowContext(), event.taskContext());
        }

        @Override
        public CompletableFuture<?> onTaskRetried(TaskRetriedEvent event) {
            return begins(event.workflowContext(), event.taskContext());
        }

        private CompletableFuture<?> begins(WorkflowContextData workflow, TaskContextData step) {
            return TimeLimits.ofStep((WorkflowContext) workflow, (TaskContext) step).filter(TimeLimits.End::kept)
                    .map(end -> records.timeLimitBegins(workflow, step, TimeLimits.Kind.STEP, end.time()))
                    .orElseGet(() -> CompletableFuture.completedFuture(null));
        }
    }
}
