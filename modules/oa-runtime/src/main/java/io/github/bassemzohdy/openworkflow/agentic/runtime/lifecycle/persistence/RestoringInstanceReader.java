package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.quarkiverse.flow.persistence.jpa.JpaInstanceOperations;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceReader;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.stream.Stream;

/** Restores workflows as {@link RestoredWorkflowInstance}. The SDK's own class cannot use a {@link StepHistory}. */
@ApplicationScoped
@Alternative
@Priority(1)
public class RestoringInstanceReader extends JpaInstanceReader {
    @Inject JpaInstanceOperations records;

    @Override
    public Stream<WorkflowInstance> scanAll(WorkflowDefinition definition, String applicationId) {
        return records.scanAll(applicationId, definition).map(info -> RestoredWorkflowInstance.of(definition, info));
    }

    @Override
    public Optional<WorkflowInstance> find(WorkflowDefinition definition, String instanceId) {
        return records.readWorkflowInfo(definition, instanceId).map(info -> RestoredWorkflowInstance.of(definition, info));
    }
}
