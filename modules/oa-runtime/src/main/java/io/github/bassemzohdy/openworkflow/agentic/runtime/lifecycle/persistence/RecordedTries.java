package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.executors.DefaultTaskExecutorFactory;
import io.serverlessworkflow.impl.executors.TaskExecutorFactory;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceHandlers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ServiceLoader;

/** Lets the engine record each failure that a workflow handles, and the end of each wait (docs/lifecycle.md, section 9.13). */
@ApplicationScoped
@Unremovable
public class RecordedTries implements WorkflowApplicationBuilderCustomizer {

    @Inject
    PersistenceInstanceHandlers handlers;

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        var writer = (EngineRecords) handlers.writer();
        builder.withTaskExecutorFactory(factory(writer));
    }

    /** Runs each {@code try} and each {@code wait} with an executor of its own, and all other steps as before. */
    public static TaskExecutorFactory factory(EngineRecords records) {
        TaskExecutorFactory others = ServiceLoader.load(TaskExecutorFactory.class).findFirst()
                .orElseGet(DefaultTaskExecutorFactory::get);
        return (position, task, definition) -> {
            if (task.getTryTask() != null) {
                return new RecordedTryExecutor.Builder(position, task.getTryTask(), definition, records);
            }
            return task.getWaitTask() != null
                    ? new RecordedWaitExecutor.Builder(position, task.getWaitTask(), definition, records)
                    : others.getTaskExecutor(position, task, definition);
        };
    }
}
