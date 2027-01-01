package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowMutableInstance;
import java.util.Map;

/**
 * A workflow whose start a crash interrupted before the engine had begun it (WP-109). It starts like a new one, but with the
 * id that the registry has recorded for it. The engine itself gives every workflow a new id.
 */
public final class InterruptedStart extends WorkflowMutableInstance {

    private InterruptedStart(WorkflowDefinition definition, String id, WorkflowModel input) {
        super(definition, id, input);
    }

    /**
     * Prepares the workflow. The engine holds it from now on, and has not started it.
     *
     * @param input as it was when the workflow was prepared for the first time; it is not validated again
     * @return false if the engine holds a workflow with this id already
     */
    public static boolean prepare(WorkflowDefinition definition, String id, Map<String, Object> input) {
        // The lock of all other workflows that get their id from outside, see RestoredWorkflowInstance.
        synchronized (definition) {
            if (HeldWorkflows.find(definition, id).isPresent()) {
                return false;
            }
            HeldWorkflows.hold(definition,
                    new InterruptedStart(definition, id, definition.application().modelFactory().fromAny(input)));
            return true;
        }
    }
}
