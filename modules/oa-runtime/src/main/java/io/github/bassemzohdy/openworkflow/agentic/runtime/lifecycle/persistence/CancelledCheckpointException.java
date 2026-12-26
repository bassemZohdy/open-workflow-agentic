package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/**
 * This workflow is cancelled, or its cancellation is recorded in the instance registry, so its checkpoint was refused.
 * Throw it only after reading that fact under a lock that also orders the cancellation.
 */
public final class CancelledCheckpointException extends ObsoleteCheckpointException {

    private static final long serialVersionUID = 1L;

    public CancelledCheckpointException() {
        super("workflow cancelled before its checkpoint");
    }
}
