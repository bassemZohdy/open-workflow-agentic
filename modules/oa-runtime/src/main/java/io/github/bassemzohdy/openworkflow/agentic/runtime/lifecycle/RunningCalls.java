package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

/** Makes calls to outside services for the steps of workflows. */
public interface RunningCalls {

    /** How many calls wait for the answer of a service now. */
    int running();
}
