package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/**
 * The recorded steps of a workflow cannot be read, or do not say with certainty where the workflow was. It is not
 * restored, because it could run a completed step again. Other workflows are not affected.
 */
public final class UnrestorableStepsException extends IllegalStateException {
    public UnrestorableStepsException(String message) {
        super(message);
    }

    public UnrestorableStepsException(String message, Throwable cause) {
        super(message, cause);
    }
}
