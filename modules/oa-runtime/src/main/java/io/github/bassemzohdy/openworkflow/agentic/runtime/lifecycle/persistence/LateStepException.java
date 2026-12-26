package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/**
 * The step ended after its workflow, or after the workflow had begun to handle the failure of the attempt around it. The
 * engine had given it up because of a time limit and gone on without it. Throw it only after reading that under the lock that
 * also orders the records of the workflow.
 */
public final class LateStepException extends ObsoleteCheckpointException {

    private static final long serialVersionUID = 1L;

    public LateStepException() {
        super("the workflow has ended, or has gone on without the step");
    }
}
