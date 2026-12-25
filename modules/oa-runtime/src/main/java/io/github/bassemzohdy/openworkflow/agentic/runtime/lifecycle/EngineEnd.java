package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import java.util.Optional;

/**
 * How the engine ended a workflow, as recorded in the registry row together with the deletion of the engine's own records
 * (WP-109, column {@code task.instance.engine_end}). The reconciler uses it if the engine's report did not arrive.
 */
public enum EngineEnd {
    /** All steps are done. */
    COMPLETED(EngineStatus.COMPLETED),
    /** An error ended it. */
    FAULTED(EngineStatus.FAULTED),
    /** It was cancelled. */
    CANCELLED(EngineStatus.CANCELLED),
    /**
     * Nobody can tell: an earlier version, which did not record the end, started this workflow. If the engine still has
     * its records it has not ended.
     */
    UNKNOWN(null);

    private final EngineStatus status;

    EngineEnd(EngineStatus status) {
        this.status = status;
    }

    /** What the engine would have reported. */
    public Optional<EngineStatus> status() {
        return Optional.ofNullable(status);
    }
}
