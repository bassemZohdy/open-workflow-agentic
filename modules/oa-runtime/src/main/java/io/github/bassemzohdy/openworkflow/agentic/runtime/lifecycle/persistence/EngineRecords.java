package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

/** What a workflow needs after a restart and the SDK does not record. */
public interface EngineRecords extends FailureRecords, PauseRecords, TimeLimitRecords {
}
