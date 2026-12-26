package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/**
 * The engine was about to begin a workflow that has begun or ended before. That was another process, while this one was
 * paused. None of the workflow's steps may run here.
 */
public final class LateBeginningException extends ObsoleteCheckpointException {

    private static final long serialVersionUID = 1L;

    public LateBeginningException() {
        super("the workflow has begun or ended before");
    }
}
