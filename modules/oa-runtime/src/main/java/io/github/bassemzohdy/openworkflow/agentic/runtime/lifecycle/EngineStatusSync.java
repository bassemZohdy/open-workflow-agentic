package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * Carries what the engine reports into the registry (WP-105c, scope item 3; ADR 0019, Cancel and Resume). The Flow
 * observer calls it when the engine emits a status change; the reconciler calls it when it polls an engine instance.
 * A poll normally repairs a missed event, except that a cause-free FAULTED poll cannot resolve a pending cancellation:
 * the pinned SDK can expose a cancellation-induced timeout as FAULTED before its cancellation event arrives. The end that
 * the engine records in the registry row ({@link EngineEnd}) knows the difference.
 *
 * <p><b>Rules.</b> The registry moves only along {@link InstanceStateMachine}. A terminal row never changes. The
 * registry records CANCELLED only when the engine reports it (ADR 0019). A STARTING row is moved to RUNNING by an
 * engine report only when the engine has the instance, which means the start was accepted; the start path in
 * {@link InstanceService} then finds the row already moved and does not overwrite it.
 */
@Singleton
public class EngineStatusSync {

    /** The result of one report. */
    public enum Result {
        /** No registry row holds this engine instance. */
        NO_ROW,
        /** The row already reflects the report. */
        UNCHANGED,
        /** The row was moved. */
        CHANGED
    }

    private static final Logger LOG = Logger.getLogger(EngineStatusSync.class);
    private static final int MAX_ATTEMPTS = 5;
    /** The sources that read the engine's status at some moment. */
    private static final Set<String> READ = Set.of("polled", "adopted");

    private final InstanceStore store;
    private final RegistryScan scan;
    private final LifecycleSettings settings;
    private final Clock clock;
    private final Holders holders;
    private final UUID process;

    @Inject
    public EngineStatusSync(InstanceStore store, RegistryScan scan, LifecycleSettings settings, WorkflowHolders holders) {
        this(store, scan, settings, Clock.systemUTC(), holders, holders.id());
    }

    /** Without records of which process holds a workflow. */
    public EngineStatusSync(InstanceStore store, RegistryScan scan, LifecycleSettings settings) {
        this(store, scan, settings, Clock.systemUTC());
    }

    public EngineStatusSync(InstanceStore store, RegistryScan scan, LifecycleSettings settings, Clock clock) {
        this(store, scan, settings, clock, Holders.unrecorded(false), null);
    }

    private EngineStatusSync(InstanceStore store, RegistryScan scan, LifecycleSettings settings, Clock clock, Holders holders,
                             UUID process) {
        this.holders = holders;
        this.process = process;
        this.store = Objects.requireNonNull(store, "store");
        this.scan = Objects.requireNonNull(scan, "scan");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * The registry steps that an engine status requires, from the current registry status. Empty when nothing changes.
     * Pure: the table of the mapping is tested without a database.
     */
    public static List<InstanceStatus> steps(InstanceStatus current, EngineStatus engine) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(engine, "engine");
        if (current.isTerminal()) {
            return List.of();
        }
        return switch (engine) {
            case PENDING, SUSPENDED -> List.of();
            case RUNNING -> current == InstanceStatus.STARTING || current == InstanceStatus.WAITING
                    ? List.of(InstanceStatus.RUNNING) : List.of();
            case WAITING -> current == InstanceStatus.STARTING
                    ? List.of(InstanceStatus.RUNNING, InstanceStatus.WAITING)
                    : current == InstanceStatus.RUNNING ? List.of(InstanceStatus.WAITING) : List.of();
            case COMPLETED -> toTerminal(current, InstanceStatus.COMPLETED);
            case FAULTED -> toTerminal(current, InstanceStatus.FAILED);
            case CANCELLED -> current == InstanceStatus.CANCEL_REQUESTED
                    ? List.of(InstanceStatus.CANCELLED)
                    : current == InstanceStatus.STARTING
                            ? List.of(InstanceStatus.RUNNING, InstanceStatus.CANCEL_REQUESTED, InstanceStatus.CANCELLED)
                            : List.of(InstanceStatus.CANCEL_REQUESTED, InstanceStatus.CANCELLED);
        };
    }

    /**
     * Applies one engine report to the registry row that holds the engine instance.
     *
     * @param source "observed" for a Flow event; "polled" or "adopted" for a status that the reconciler read; "recorded" for
     *               the end that the engine recorded ({@link EngineEnd}); "absent" for a cancelled workflow that the engine
     *               cannot go on with; "started" or "reauthorized" for a repair
     */
    public Result observe(String engineInstanceId, EngineStatus status, String source) {
        Objects.requireNonNull(engineInstanceId, "engineInstanceId");
        Objects.requireNonNull(status, "status");
        Optional<RegistryScan.Ref> ref = scan.byEngineInstanceId(engineInstanceId);
        if (ref.isEmpty()) {
            return Result.NO_ROW;
        }
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            InstanceRecord row = store.find(ref.get().tenant(), Ulid.parse(ref.get().id()))
                    .orElseThrow(() -> new IllegalStateException("registry row vanished for engine instance "
                            + engineInstanceId));
            // The SDK can expose FAULTED after cancellation of a timed task before its cancellation report arrives.
            // A status poll has no cause, so do not convert a pending cancellation into an irreversible failure.
            if (READ.contains(source) && status == EngineStatus.FAULTED
                    && row.status() == InstanceStatus.CANCEL_REQUESTED) {
                return attempt == 0 ? Result.UNCHANGED : Result.CHANGED;
            }
            if (!holders.lost(Set.of(engineInstanceId)).isEmpty()) {
                // What the engine of this process says about it no longer counts.
                LOG.debugf("another process holds instance %s; engine status %s is not applied", row.id(), status);
                return Result.UNCHANGED;
            }
            List<InstanceStatus> steps = steps(row.status(), status);
            if (steps.isEmpty()) {
                return attempt == 0 ? Result.UNCHANGED : Result.CHANGED;
            }
            try {
                InstanceRecord current = row;
                for (InstanceStatus next : steps) {
                    current = advance(current, next, status, source);
                }
                return Result.CHANGED;
            } catch (StaleVersionException moved) {
                // Another writer changed the row between our read and our write. Read again and plan again.
                LOG.debugf("registry row %s changed while the engine status was applied; retrying", row.id());
            } catch (IllegalTransitionException impossible) {
                // The plan came from the state machine, so this is a row that changed under us into a state
                // the report does not reach. The next report or poll decides; nothing is forced.
                WorkflowLog.about(row.id(), null,
                        () -> LOG.warnf("engine status %s not applied to %s: %s", status, row.id(), impossible.getMessage()));
                return Result.UNCHANGED;
            }
        }
        throw new IllegalStateException("registry row for engine instance " + engineInstanceId
                + " kept changing while the engine status was applied");
    }

    private InstanceRecord advance(InstanceRecord current, InstanceStatus next, EngineStatus engine, String source) {
        Instant now = Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
        Instant deadline = null;
        if (next == InstanceStatus.WAITING) { // A "wait" is no wait for somebody. The limit counts from its end.
            Instant pauseEnd = scan.pauseEnd(current.engineInstanceId()).orElse(now);
            deadline = (pauseEnd.isAfter(now) ? pauseEnd : now).plus(settings.waitDeadline);
        }
        InstanceRecord successor = current.successor(now, next, current.engineInstanceId(),
                current.startAttempts(), current.lastError(), deadline);
        return store.replace(successor, current.version(), "engine." + source + "." + engine.name(),
                InstanceService.RUNTIME_ACTOR, process);
    }

    private static List<InstanceStatus> toTerminal(InstanceStatus current, InstanceStatus terminal) {
        return current == InstanceStatus.STARTING
                ? List.of(InstanceStatus.RUNNING, terminal)
                : List.of(terminal);
    }
}
