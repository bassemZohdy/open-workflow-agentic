package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/**
 * A checkpoint was refused because the step it belongs to does not count any more. It is obsolete, not lost:
 * {@link PersistenceCommitGate} holds this one step, which never continues, and lets everything else run on. The same goes for
 * a whole workflow that does not count.
 */
public abstract sealed class ObsoleteCheckpointException extends IllegalStateException
        permits CancelledCheckpointException, OverdueCheckpointException, LateBeginningException, LateStepException,
                HeldElsewhereException {

    private static final long serialVersionUID = 1L;

    ObsoleteCheckpointException(String message) {
        super(message);
    }
}
