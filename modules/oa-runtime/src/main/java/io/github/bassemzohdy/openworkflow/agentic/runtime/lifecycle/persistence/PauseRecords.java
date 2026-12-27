package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContextData;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/** Records when a {@code wait} ends, so that a restart does not make it longer. */
@FunctionalInterface
public interface PauseRecords {

    /**
     * @param end when the step ends if it begins now
     * @return when it ends: earlier if this run of the step began before a restart
     */
    CompletableFuture<Instant> pauseBegins(WorkflowContextData workflow, TaskContextData pause, Instant end);
}
