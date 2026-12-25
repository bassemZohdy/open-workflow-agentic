package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowError;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/** Records that a workflow handles a failure, so that it goes on with that after a restart. */
@FunctionalInterface
public interface FailureRecords {

    /**
     * @param attempted   the {@code try} whose attempt failed
     * @param attempt     which attempt, counted from 0
     * @param nextAttempt when the next attempt begins; null as long as that is not decided
     * @return completes when the record is stored; the workflow must not go on before
     */
    CompletableFuture<Void> failureHandled(WorkflowContextData workflow, TaskContextData attempted, int attempt,
            WorkflowError error, Instant nextAttempt);
}
