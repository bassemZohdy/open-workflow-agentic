package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContextData;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/** Records when the time of a step is over, so that a restart does not give it more. */
@FunctionalInterface
public interface TimeLimitRecords {

    CompletableFuture<Void> timeLimitBegins(WorkflowContextData workflow, TaskContextData step, TimeLimits.Kind kind, Instant end);
}
