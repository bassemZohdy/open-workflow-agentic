package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/** Another process has gone on with the workflow, because this one did not renew its lease in time or was replaced. */
public final class HeldElsewhereException extends ObsoleteCheckpointException {

    private static final long serialVersionUID = 1L;

    public HeldElsewhereException() {
        super("another process holds the workflow");
    }
}
