package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import java.util.Collection;
import java.util.Set;

/** Which process may go on with a workflow (WP-109, ADR 0042). */
public interface Holders {

    /** The answer to a claim. */
    enum Claim {
        /** This process has held the workflow before. */
        HELD,
        /** This process holds it from now on. The one before is gone, or there was none. */
        TAKEN,
        /** Another process holds it, or could be about to begin it. */
        ELSEWHERE
    }

    /** Claims a workflow for this process. Only one process at a time gets it. */
    Claim claim(String instanceId);

    /** Gives a workflow back that this process cannot go on with, so that another one can try. */
    void release(String instanceId);

    /** Those of these workflows that another process holds while its lease is valid, or could be about to begin. */
    Set<String> runElsewhere(Collection<String> instanceIds);

    /** Those of these workflows, by the ids of the engine, that this process held and another one holds now. */
    Set<String> lost(Collection<String> engineInstanceIds);

    /** How often this process came back after its lease had expired. */
    default int returns() {
        return 0;
    }

    /** Says that the workflows are stopped here that were lost until it came back so often. */
    default void lostAreStopped(int returns) {
    }

    /** Ends what lost processes still block in the database. */
    default void endLostSessions() {
    }

    /** Whether it is known which process holds a workflow. */
    default boolean areKnown() {
        return true;
    }

    /** Without records: the only process holds everything, and one of several knows nothing about the others. */
    static Holders unrecorded(boolean several) {
        return new Holders() {
            @Override
            public Claim claim(String instanceId) {
                return several ? Claim.ELSEWHERE : Claim.HELD;
            }

            @Override
            public void release(String instanceId) {
            }

            @Override
            public Set<String> runElsewhere(Collection<String> instanceIds) {
                return Set.of();
            }

            @Override
            public Set<String> lost(Collection<String> engineInstanceIds) {
                return Set.of();
            }

            @Override
            public boolean areKnown() {
                return !several;
            }
        };
    }
}
