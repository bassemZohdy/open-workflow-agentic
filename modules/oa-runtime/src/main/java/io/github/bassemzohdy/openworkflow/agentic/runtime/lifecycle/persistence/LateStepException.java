package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/**
 * The step ended after its workflow. The engine had given it up because of a time limit and gone on without it, and the
 * records of the workflow are gone. Throw it only after reading that under the lock that also orders their removal.
 */
public final class LateStepException extends ObsoleteCheckpointException {

    private static final long serialVersionUID = 1L;

    public LateStepException() {
        super("the workflow of the step has ended");
    }
}
