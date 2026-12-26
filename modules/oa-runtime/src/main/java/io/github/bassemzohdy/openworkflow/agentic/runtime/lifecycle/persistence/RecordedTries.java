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

/** Lets the engine record each failure that a workflow handles (docs/lifecycle.md, section 9.13). */
@ApplicationScoped
@Unremovable
public class RecordedTries implements WorkflowApplicationBuilderCustomizer {

    @Inject
    PersistenceInstanceHandlers handlers;

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        builder.withTaskExecutorFactory(factory((FailureRecords) handlers.writer()));
    }

    /** Runs each {@code try} with {@link RecordedTryExecutor}, and all other steps as before. */
    public static TaskExecutorFactory factory(FailureRecords records) {
        TaskExecutorFactory others = ServiceLoader.load(TaskExecutorFactory.class).findFirst()
                .orElseGet(DefaultTaskExecutorFactory::get);
        return (position, task, definition) -> task.getTryTask() == null
                ? others.getTaskExecutor(position, task, definition)
                : new RecordedTryExecutor.Builder(position, task.getTryTask(), definition, records);
    }
}
