package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/**
 * The checkpoint could not commit before the time limit of its step, or of a step around it. The engine then goes on as if
 * the step had not been completed, and so do the records. Throw it only where that rolls the whole checkpoint back.
 */
public final class OverdueCheckpointException extends ObsoleteCheckpointException {

    private static final long serialVersionUID = 1L;

    public OverdueCheckpointException() {
        super("the time limit of the step ends before its checkpoint can commit");
    }
}
