package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

/** Work that holds database connections for longer than a transaction, and needs others meanwhile. */
public interface HeldConnections {
    /** How many it can hold at the same time. */
    int most();
}
