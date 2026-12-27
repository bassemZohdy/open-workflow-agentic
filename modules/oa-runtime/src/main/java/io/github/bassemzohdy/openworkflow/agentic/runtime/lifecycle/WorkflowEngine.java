package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The workflow engine as the lifecycle sees it (ADR 0019): it executes a pinned definition and nothing else. Start is
 * two steps so that the engine's instance id can be recorded before the engine runs anything. A crash between the two
 * steps leaves a registry row with a known id and no engine work, which the reconciler (WP-105c) can repair with
 * {@link #prepareAgain}.
 *
 * <p><b>Failure semantics.</b> {@link #hasDefinition} is false for an unknown pinned version. {@link #prepare} and
 * {@link EngineLaunch#start()} throw on failure; a caller must treat a throw as "not confirmed", never as "started
 * nothing and may run again under a new id".
 *
 * <p>The methods after {@link #prepare} serve the reconciler and the status observer (WP-105c). Their defaults answer
 * "unknown" (empty, false, none), so an implementation that does not override them is treated as an engine with no
 * instances in memory, and the reconciler then repairs nothing that needs the engine.
 */
public interface WorkflowEngine {

    /** True when this engine holds the pinned definition version. */
    boolean hasDefinition(DefinitionRef definition);

    /**
     * How long an instance of this definition may take from its creation on; empty without a limit. It has no default, because
     * an engine that does not tell its limits would let such workflows run for any time.
     */
    Optional<Duration> timeLimit(DefinitionRef definition);

    /**
     * Creates the engine instance for the input and gives it its id. It does not start the instance.
     *
     * @throws IllegalStateException if the definition is not held
     */
    EngineLaunch prepare(DefinitionRef definition, Map<String, Object> input);

    /** A prepared engine instance: its id is fixed, and {@link #start()} starts it without waiting for completion. */
    interface EngineLaunch {

        /** The engine's id of the instance. */
        String engineInstanceId();

        /** Starts the instance. Returns when the engine has accepted it, not when it finishes. */
        void start();

        /**
         * Discards a prepared instance that the registry could not accept. The default reports that the engine has no
         * discard operation; implementations should cancel the still-pending instance when they support it.
         *
         * @return true when the engine accepted the discard request
         */
        default boolean discard() {
            return false;
        }
    }

    /**
     * Prepares an instance again whose start a crash interrupted (WP-109). It keeps the id that it was given then, because the
     * registry and everything else refers to it. The engine holds it afterwards like a restored one, and
     * {@link #startRestored} starts it. The caller has to know that the engine had not begun it, so that none of its steps has
     * run, and that no other process holds it.
     *
     * @return false if the engine holds the instance, does not hold its definition, or does not tell when it begins one
     */
    default boolean prepareAgain(DefinitionRef definition, String engineInstanceId, Map<String, Object> input) {
        return false;
    }

    /** An instance the engine holds in memory, with its status as the engine reports it. */
    record ActiveInstance(String engineInstanceId, EngineStatus status) {
    }

    /**
     * The instance with this engine id, if the engine holds it in memory. Empty when the engine does not hold it:
     * it was never restored, it finished, or it was cancelled and removed.
     */
    default Optional<ActiveInstance> activeInstance(DefinitionRef definition, String engineInstanceId) {
        return Optional.empty();
    }

    /** The ids of the instances the engine holds in memory for one pinned definition version. */
    default List<String> activeInstanceIds(DefinitionRef definition) {
        return List.of();
    }

    /** Every pinned definition version the engine holds. */
    default List<DefinitionRef> definitions() {
        return List.of();
    }

    /**
     * Starts an instance the engine holds in memory but has not started: a restored instance (PENDING) that Quarkus
     * Flow does not start by itself (WP-003, fact 1; ADR 0019, Resume). Returns false when the instance is absent or
     * is not pending, so a running instance is never started twice.
     */
    default boolean startRestored(DefinitionRef definition, String engineInstanceId) {
        return false;
    }

    /**
     * Asks the engine to cancel an instance it holds. The removal is asynchronous (WP-003, Q05): true means the engine
     * accepted the request, not that the instance is gone. The registry learns the outcome from the engine's report.
     */
    default boolean cancel(DefinitionRef definition, String engineInstanceId) {
        return false;
    }

    /**
     * Ends an instance that was not started in this process, so that none of its steps runs (WP-109). The engine cancels
     * only what was started; it refuses {@link #cancel} for an instance that is held back after a restart, and it does not
     * hold one that it could not restore or whose start it never stored. It reports this end like a cancel. The caller has
     * to know that the instance has not ended before and that no other process runs it.
     *
     * @return false if the instance is started or is being started, if {@link #cancel} works for it before its start, or if
     *         the engine does not hold its definition
     */
    default boolean end(DefinitionRef definition, String engineInstanceId) {
        return false;
    }

    /**
     * Restores an instance from the records of the engine, as at the start of the process, for a workflow that this process
     * has taken over from another one (WP-109). {@link #startRestored} starts it.
     *
     * @return false if the engine holds no definition or no records of it, or cannot go on with them
     */
    default boolean restore(DefinitionRef definition, String engineInstanceId) {
        return false;
    }

    /**
     * Stops an instance that another process goes on with now (WP-109). Its steps end here, and nothing is recorded or
     * reported about it. This takes effect asynchronously.
     */
    default void abandon(DefinitionRef definition, String engineInstanceId) {
    }
}
