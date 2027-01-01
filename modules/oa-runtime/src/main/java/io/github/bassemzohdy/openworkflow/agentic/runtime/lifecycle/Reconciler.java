package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.quarkiverse.flow.internal.WorkflowApplicationReadyEvent;
import io.quarkus.runtime.Startup;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.annotation.Priority;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.Map;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.jboss.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The startup and periodic reconciler (ADR 0019, Resume and Retries; ADR 0023, decision 7; WP-105c).
 *
 * <p><b>When it runs.</b> It starts only after Flow has warmed its definitions and restored the waiting instances. The
 * signal is Flow's {@link WorkflowApplicationReadyEvent}. {@code WorkflowRestore} observes that event at the default
 * priority, so this observer uses a later priority and runs after the restore. A warm-up that never finishes is
 * reported after {@code agentic.reconciler.warmup-timeout}; nothing is sleeping on a guessed delay.
 *
 * <p><b>Concurrency.</b> Several nodes may run it. Each registry row is repaired under a Postgres session advisory lock,
 * taken on a connection of its own and released after the repair. A second reconciler that cannot take the lock skips
 * the row. The lock is never held while a row lock is taken on the same thread, and the engine is never called inside
 * a database transaction, so an engine report on the same thread cannot wait on a lock this thread holds.
 *
 * <p><b>Repairs.</b> See docs/lifecycle.md, section Reconciler, for the table of conditions, actions and tests.
 */
@Singleton
@Startup
public class Reconciler {

    private static final Logger LOG = Logger.getLogger(Reconciler.class);
    private static final Duration AUDIT_WINDOW = Duration.ofHours(1);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(10);
    /** How long a pass waits for a place next to the starts of new workflows. */
    private static final Duration PLACE_TIMEOUT = Duration.ofSeconds(5);
    /** What the engine reports of a workflow that goes on no more. */
    private static final Set<EngineStatus> ENDED =
            Set.of(EngineStatus.COMPLETED, EngineStatus.FAULTED, EngineStatus.CANCELLED);

    /** The history reason of an instance that waits for a person to renew its delegated authority. */
    public static final String REASON_REAUTHORIZATION = "reauthorization.required";

    /** Where the reconciler is in its life. */
    public enum State {
        /** Disabled by configuration. Only {@link #reconcileOnce()} runs passes. */
        DISABLED,
        /** Waiting for Flow's definition warm-up. */
        AWAITING_WARMUP,
        /** Warm-up did not finish within the timeout. Nothing is repaired. */
        WARMUP_TIMED_OUT,
        /** Running passes. */
        RUNNING
    }

    /** The counts of one pass. */
    public static final class ReconcileReport {
        private final Map<String, Integer> counts = new TreeMap<>();
        /** After the first wait without success the pass does not wait again, so that deadlines are not late, too. */
        private volatile boolean noPlaces;

        synchronized void bump(String key) {
            counts.merge(key, 1, Integer::sum);
        }

        /** How many times a condition was seen or a repair made in the pass. */
        public synchronized int count(String key) {
            return counts.getOrDefault(key, 0);
        }

        /** Every count of the pass, by key, in key order. Read-only. */
        public Map<String, Integer> counts() {
            return java.util.Collections.unmodifiableMap(counts);
        }

        @Override
        public String toString() {
            return counts.toString();
        }
    }

    @Inject
    FlowEngineObserver observer;
    @Inject
    PendingCancellationReceiptRecovery testReceiptRecovery;
    @Inject
    Instance<WorkflowApplication> application;
    @ConfigProperty(name = "agentic.test.pending-cancellation-receipt-recovery", defaultValue = "false")
    boolean receiptRecoveryEnabled;
    @ConfigProperty(name = "quarkus.profile", defaultValue = "prod")
    String profile;
    /** How many workflows a pass resumes or repairs at the same time. */
    @ConfigProperty(name = "agentic.reconciler.parallel-repairs", defaultValue = "3")
    int parallelRepairs = 1;

    private final InstanceStore store;
    private final WorkflowEngine engine;
    private final EngineStatusSync sync;
    private final RegistryScan scan;
    private final RepairStore repairs;
    private final LifecycleSettings settings;
    private final DataSource dataSource;
    private final StartAdmission coordinationBudget;
    private final Clock clock;
    private final Predicate<String> tenantScope;
    private final Turn<RegistryScan.DeadlineRef> lifetimes = new Turn<>(RegistryScan.DeadlineRef::ref);
    private final Turn<RegistryScan.DeadlineRef> waits = new Turn<>(RegistryScan.DeadlineRef::ref);
    private final Turn<RegistryScan.StaleRef> starts = new Turn<>(RegistryScan.StaleRef::ref);
    private final Turn<RegistryScan.StaleRef> cancels = new Turn<>(RegistryScan.StaleRef::ref);
    private String agentCursor = "";
    private final Holders holders;
    /** Workflows that another process goes on with, while the engine here still has them. By the id of the engine. */
    private volatile Set<String> lost = Set.of();
    /** Workflows that this process cannot go on with. Another one may have the definition for them. */
    private final Set<String> notRestorable = ConcurrentHashMap.newKeySet();
    private final ResumeGate gate;
    private final RestoreCheckpointGate checkpoints;
    private final ScheduledExecutorService executor;
    /** Null if one workflow is repaired after the other. */
    private ExecutorService repairers;
    private final AtomicBoolean warmedUp = new AtomicBoolean();
    private volatile State state;
    private volatile OptionalInt absent = OptionalInt.empty();

    @Inject
    public Reconciler(InstanceStore store, WorkflowEngine engine, EngineStatusSync sync, RegistryScan scan,
                      RepairStore repairs, LifecycleSettings settings, DataSource dataSource, ResumeGate gate,
                      RestoreCheckpointGate checkpoints, StartAdmission coordinationBudget, WorkflowHolders holders) {
        this(store, engine, sync, scan, repairs, settings, dataSource, Clock.systemUTC(), tenant -> true, gate,
                checkpoints, Objects.requireNonNull(coordinationBudget, "coordinationBudget"),
                Objects.requireNonNull(holders, "holders"));
    }

    /** Existing explicit callers can provide a shared budget via the full constructor. */
    public Reconciler(InstanceStore store, WorkflowEngine engine, EngineStatusSync sync, RegistryScan scan,
                      RepairStore repairs, LifecycleSettings settings, DataSource dataSource, ResumeGate gate,
                      RestoreCheckpointGate checkpoints) {
        this(store, engine, sync, scan, repairs, settings, dataSource, Clock.systemUTC(), tenant -> true, gate, checkpoints);
    }

    public Reconciler(InstanceStore store,WorkflowEngine engine,EngineStatusSync sync,RegistryScan scan,
                      RepairStore repairs,LifecycleSettings settings,DataSource dataSource,ResumeGate gate) {
        this(store,engine,sync,scan,repairs,settings,dataSource,Clock.systemUTC(),tenant->true,gate,RestoreCheckpointGate.ALLOW);
    }

    /**
     * The same reconciler with an explicit clock and a tenant filter. Tests use the filter to limit a pass to the
     * rows they created; production uses the container constructor.
     */
    public Reconciler(InstanceStore store, WorkflowEngine engine, EngineStatusSync sync, RegistryScan scan,
                      RepairStore repairs, LifecycleSettings settings, DataSource dataSource, Clock clock,
                      Predicate<String> tenantScope) {
        this(store, engine, sync, scan, repairs, settings, dataSource, clock, tenantScope, ResumeGate.ALLOW);
    }

    /** As above, with the gate that decides whether a restored instance may run again (WP-102). */
    public Reconciler(InstanceStore store, WorkflowEngine engine, EngineStatusSync sync, RegistryScan scan,
                      RepairStore repairs, LifecycleSettings settings, DataSource dataSource, Clock clock,
                      Predicate<String> tenantScope, ResumeGate gate) {
        this(store,engine,sync,scan,repairs,settings,dataSource,clock,tenantScope,gate,RestoreCheckpointGate.ALLOW);
    }

    public Reconciler(InstanceStore store,WorkflowEngine engine,EngineStatusSync sync,RegistryScan scan,
                      RepairStore repairs,LifecycleSettings settings,DataSource dataSource,Clock clock,
                      Predicate<String> tenantScope,ResumeGate gate,RestoreCheckpointGate checkpoints) {
        this(store, engine, sync, scan, repairs, settings, dataSource, clock, tenantScope, gate, checkpoints, null);
    }

    public Reconciler(InstanceStore store,WorkflowEngine engine,EngineStatusSync sync,RegistryScan scan,
                      RepairStore repairs,LifecycleSettings settings,DataSource dataSource,Clock clock,
                      Predicate<String> tenantScope,ResumeGate gate,RestoreCheckpointGate checkpoints,
                      StartAdmission coordinationBudget) {
        this(store, engine, sync, scan, repairs, settings, dataSource, clock, tenantScope, gate, checkpoints, coordinationBudget,
                Holders.unrecorded(settings.multiReplica));
    }

    public Reconciler(InstanceStore store, WorkflowEngine engine, EngineStatusSync sync, RegistryScan scan,
                      RepairStore repairs, LifecycleSettings settings, DataSource dataSource, Clock clock,
                      Predicate<String> tenantScope, ResumeGate gate, RestoreCheckpointGate checkpoints,
                      StartAdmission coordinationBudget, Holders holders) {
        this.holders = Objects.requireNonNull(holders, "holders");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.checkpoints=Objects.requireNonNull(checkpoints,"checkpoints");
        this.store = Objects.requireNonNull(store, "store");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.sync = Objects.requireNonNull(sync, "sync");
        this.scan = Objects.requireNonNull(scan, "scan");
        this.repairs = Objects.requireNonNull(repairs, "repairs");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.coordinationBudget = coordinationBudget;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tenantScope = Objects.requireNonNull(tenantScope, "tenantScope");
        this.state = settings.reconcilerEnabled ? State.AWAITING_WARMUP : State.DISABLED;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "agentic-reconciler");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Arms the warm-up watchdog. The reconciler is a startup bean, so this runs when the application starts. */
    @PostConstruct
    void armWatchdog() {
        if (receiptRecoveryEnabled && !"itest".equals(profile))
            throw new IllegalStateException("pending cancellation receipt recovery requires the itest profile");
        if (parallelRepairs < 1) {
            throw new IllegalArgumentException("agentic.reconciler.parallel-repairs must be at least 1");
        }
        // At least one place is left for new workflows, unless there is only one.
        int most = coordinationBudget == null ? parallelRepairs
                : Math.min(parallelRepairs, coordinationBudget.capacity() - 1);
        if (most > 1) {
            repairers = Executors.newFixedThreadPool(most, runnable -> {
                Thread thread = new Thread(runnable, "agentic-repair");
                thread.setDaemon(true);
                return thread;
            });
        }
        if (state == State.AWAITING_WARMUP) {
            executor.schedule(this::warmupWatchdog, settings.warmupTimeout.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
        if (repairers != null) repairers.shutdownNow();
    }

    /** Where the reconciler is in its life. */
    public State state() {
        return state;
    }

    /**
     * How many workflows should run and do not, because the engine does not have them, as the last full pass found it. Empty
     * before the first one. With several replicas each one counts all those that no replica runs.
     */
    public OptionalInt absent() {
        return holders.areKnown() ? absent : OptionalInt.empty();
    }

    /**
     * Runs after the restore, because of the later priority. Starts the startup pass on the reconciler's own
     * thread, so the warm-up thread is not held by repairs.
     */
    @Priority(jakarta.interceptor.Interceptor.Priority.APPLICATION + 1000)
    void onWorkflowReady(@Observes WorkflowApplicationReadyEvent event) {
        if (state == State.DISABLED || !warmedUp.compareAndSet(false, true)) {
            return;
        }
        LOG.infof("lifecycle reconciler: definitions warmed up and restored (application %s)", event.id());
        executor.execute(this::startupPass);
    }

    private void warmupWatchdog() {
        if (!warmedUp.get()) {
            state = State.WARMUP_TIMED_OUT;
            LOG.errorf("lifecycle reconciler: definitions did not warm up within %s; no repairs will run",
                    settings.warmupTimeout);
        }
    }

    private void startupPass() {
        try {
            ReconcileReport report = reconcileOnce();
            LOG.infof("lifecycle reconciler: startup pass complete %s", report);
        } catch (RuntimeException failed) {
            LOG.error("lifecycle reconciler: startup pass failed; the periodic pass will retry", failed);
        } finally {
            state = State.RUNNING;
            executor.scheduleWithFixedDelay(this::periodicPass, settings.interval.toMillis(),
                    settings.interval.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    private void periodicPass() {
        try {
            ReconcileReport report = reconcileOnce();
            if (report.counts.values().stream().anyMatch(n -> n > 0)) {
                LOG.infof("lifecycle reconciler: periodic pass %s", report);
            }
        } catch (RuntimeException failed) {
            LOG.error("lifecycle reconciler: periodic pass failed", failed);
        }
    }

    /**
     * Operator entry point for 105d ("retry"): retries the start of one STARTING row now. The staleness and backoff
     * checks are skipped, because an operator asked. Other statuses are left alone.
     */
    public ReconcileReport retry(String tenant, String instanceId) {
        ReconcileReport report = new ReconcileReport();
        RegistryScan.Ref ref = new RegistryScan.Ref(instanceId, tenant);
        Instant now = clock.instant();
        report.bump(withInstance(instanceId, () -> repairStarting(ref, now, true)) ? "retry.examined" : "busy");
        return report;
    }

    /**
     * Operator entry point for 105d ("recover"): repairs one row by its status, as a pass would, without the
     * staleness checks. STARTING rows are started or failed; WAITING rows past their deadline are cancelled or failed,
     * otherwise WAITING and RUNNING rows are resumed or followed; CANCEL_REQUESTED rows are sent to the engine again.
     */
    public ReconcileReport recover(String tenant, String instanceId) {
        ReconcileReport report = new ReconcileReport();
        RegistryScan.Ref ref = new RegistryScan.Ref(instanceId, tenant);
        Instant now = clock.instant();
        report.bump(withInstance(instanceId, () -> {
            switch (load(ref).status()) {
                case STARTING -> repairStarting(ref, now, true);
                case WAITING -> {
                    repairDeadline(ref, now);
                    repairLifetime(ref, now);
                    repairRegistryRow(report, ref, now, true);
                }
                case RUNNING -> {
                    repairLifetime(ref, now);
                    repairRegistryRow(report, ref, now, true);
                }
                case CANCEL_REQUESTED -> repairCancel(ref, now, true);
                default -> {
                    // Terminal rows never change.
                }
            }
        }) ? "recover.examined" : "busy");
        return report;
    }

    /**
     * One full pass over the registry. Safe to call at any time, from tests or from another thread; rows that another
     * reconciler is repairing are skipped.
     */
    public ReconcileReport reconcileOnce() {
        if (observer != null) observer.retryCancellationReports();
        ReconcileReport report = new ReconcileReport();
        Instant now = clock.instant();
        holders.endLostSessions();
        lostWorkflows(report);
        startingRows(report, now);
        deadlinesPassed(report, now);
        lifetimesExceeded(report, now);
        registryRows(report, now);
        absent = OptionalInt.of(report.count("absent"));
        unregisteredEngineInstances(report, now);
        stuckCancels(report, now);
        agentRuns(report, now);
        return report;
    }

    // ---- which process goes on with a workflow --------------------------------------------------------------------

    /** Stops the workflows that another process took over, because this one did not renew its lease in time. */
    private void lostWorkflows(ReconcileReport report) {
        int returns = holders.returns();
        Set<String> lostNow = new HashSet<>();
        for (DefinitionRef definition : engine.definitions()) {
            for (String engineId : holders.lost(engine.activeInstanceIds(definition))) {
                lostNow.add(engineId);
                report.bump("lost");
                if (!lost.contains(engineId)) {
                    WorkflowLog.aboutEngine(engineId, null, () -> LOG.warnf(
                            "another process goes on with the workflow with the engine id %s; it ends here", engineId));
                    engine.abandon(definition, engineId);
                }
            }
        }
        lost = Set.copyOf(lostNow);
        holders.lostAreStopped(returns);
    }

    /** Whether this process decides about the workflow. It takes one over whose process is gone. */
    private boolean isHeldHere(InstanceRecord row) {
        if (lost.contains(String.valueOf(row.engineInstanceId())) || settings.multiReplica && !canGoOn(row)) return false;
        return holders.claim(row.id().value()) != Holders.Claim.ELSEWHERE;
    }

    /** Otherwise another replica may have the definition for it. */
    private boolean canGoOn(InstanceRecord row) {
        return engine.hasDefinition(row.definition()) && !notRestorable.contains(String.valueOf(row.engineInstanceId()));
    }

    /** What the engine here has of the workflow. It restores one that this process takes over. */
    private Optional<WorkflowEngine.ActiveInstance> here(InstanceRecord row) {
        String engineId = row.engineInstanceId();
        if (lost.contains(engineId)) return Optional.empty();
        Optional<WorkflowEngine.ActiveInstance> view = engine.activeInstance(row.definition(), engineId);
        if (view.isPresent() || !canGoOn(row)
                || holders.claim(row.id().value()) != Holders.Claim.TAKEN || scan.engineEnd(row.id().value()).isPresent()) {
            return view;
        }
        boolean restored;
        try {
            restored = engine.restore(row.definition(), engineId);
        } catch (RuntimeException unavailable) {
            holders.release(row.id().value()); // The next pass tries again.
            throw unavailable;
        }
        if (restored) {
            repairs.record("takeover", row.id().value(), "restored", "the process that ran it is gone");
            return engine.activeInstance(row.definition(), engineId);
        }
        if (settings.multiReplica && !scan.isPrepared(row.id().value())) {
            notRestorable.add(engineId);
            WorkflowLog.about(row.id(), null, () -> LOG.warnf("instance %s lost its process and cannot go on in this one; "
                    + "another replica can try", row.id()));
            holders.release(row.id().value());
        }
        return view;
    }

    // ---- (i) STARTING rows: retry the start, bounded, or fail the row ---------------------------------------------

    private void startingRows(ReconcileReport report, Instant now) {
        Instant stale = now.minus(settings.startStaleAfter);
        starts.take((after, through) -> scan.stalePage(InstanceStatus.STARTING, stale, settings.batchSize, after, through),
                ref -> examine(report, ref.id(), "starting.examined", () -> repairStarting(ref, now, false)));
    }

    private void repairStarting(RegistryScan.Ref ref, Instant now, boolean force) {
        InstanceRecord row = load(ref);
        if (row.status() != InstanceStatus.STARTING) {
            return;
        }
        repairLifetime(ref, now);
        row = load(ref);
        if (row.status() != InstanceStatus.STARTING) return;
        if (!force && isRecent(row, now)) {
            return;
        }
        if (row.engineInstanceId() != null) {
            Optional<WorkflowEngine.ActiveInstance> view = here(row);
            if (endedInEngine(row, view)) return;
            if (view.isPresent()) {
                adopt(row, view.get());
                return;
            }
            if (!isHeldHere(row)) {
                // An absent local view does not establish whether another replica accepted the recorded start.
                auditOnce("start", row.id().value(), "unconfirmed", "engine instance is not local", now);
                return;
            }
        }
        if (settings.multiReplica && !canGoOn(row)) {
            // For example of the next release, which another replica has.
            auditOnce("start", row.id().value(), "unconfirmed", "this replica does not have the definition", now);
            return;
        }
        if (!startIsDue(row, now, force)) {
            return;
        }
        if (row.engineInstanceId() == null) {
            prepareAndStart(row, now);
        } else if (!scan.isPrepared(row.id().value()) || !startAgain(row, now)) {
            recordMissingEngineInstance(row, now);
        }
    }

    /** The process that wrote it, or the one before it, may still be starting the workflow. */
    private boolean isRecent(InstanceRecord row, Instant now) {
        return !row.updatedAt().isBefore(now.minus(settings.startStaleAfter));
    }

    /** Whether the next attempt to start a workflow is due. After the last one it is given up. */
    private boolean startIsDue(InstanceRecord row, Instant now, boolean force) {
        if (row.startAttempts() >= settings.startMaxAttempts) {
            fail(row, now, "start.exhausted");
            return false;
        }
        return force || row.startAttempts() == 0 || !row.updatedAt().plus(backoff(row.startAttempts())).isAfter(now);
    }

    /**
     * Starts a workflow again whose start a crash interrupted before the engine had begun it (WP-109). None of its steps has
     * run, so it starts from the beginning, with the engine's id that the registry already holds. This counts as an attempt
     * even if it succeeds: the start itself could be what stops the process.
     *
     * <p>To be called for a workflow that is prepared and that the engine does not hold, with one replica only: another one
     * could be about to start it.
     *
     * @return false if the engine cannot start it here
     */
    private boolean startAgain(InstanceRecord row, Instant now) {
        // Neither the engine nor the number of attempts changes while the workflow must not run.
        if (!prepareResume(row, now)) return true;
        if (!engine.prepareAgain(row.definition(), row.engineInstanceId(), row.input())) return false;
        InstanceRecord counted;
        try {
            counted = store.replace(row.successor(now, row.status(), row.engineInstanceId(), row.startAttempts() + 1,
                    "InterruptedStart", row.waitDeadline()), row.version(), "reconciler.start.interrupted",
                    InstanceService.RUNTIME_ACTOR);
        } catch (StaleVersionException moved) {
            // For example a cancellation. The engine holds the workflow now, so the next pass starts or ends it.
            LOG.debugf("instance %s changed before its interrupted start was repeated", row.id());
            return true;
        }
        repairs.record("start", row.id().value(), "interrupted", "the engine had not begun it; attempt "
                + counted.startAttempts());
        adopt(counted, new WorkflowEngine.ActiveInstance(row.engineInstanceId(), EngineStatus.PENDING));
        return true;
    }

    /** The engine holds the instance: the start was accepted before the registry recorded it. */
    private void adopt(InstanceRecord row, WorkflowEngine.ActiveInstance view) {
        if (view.status() == EngineStatus.PENDING) {
            // Prepared in memory and not started: the start never reached the engine. Start it now.
            if(!prepareResume(row,clock.instant())) return;
            if (engine.startRestored(row.definition(), row.engineInstanceId())) {
                repairs.record("start", row.id().value(), "started", "adopted pending instance");
                sync.observe(row.engineInstanceId(), EngineStatus.RUNNING, "started");
            }
            return;
        }
        sync.observe(row.engineInstanceId(), view.status(), "adopted");
    }

    private void prepareAndStart(InstanceRecord row, Instant now) {
        // A committed STARTING row is not itself authority to begin work after a crash.
        var decision = gateDecision(row);
        if (!decision.proceeds()) { holdResume(row, decision, clock.instant()); return; }
        var ref = new RegistryScan.Ref(row.id().value(), row.tenant());
        repairLifetime(ref, clock.instant());
        var current = store.find(row.tenant(), row.id()).orElseThrow();
        if (current.status() != InstanceStatus.STARTING || current.version() != row.version()
                || current.engineInstanceId() != null) return;
        decision = gateDecision(current); // Registry and lifetime I/O may have outlasted the prior check.
        if (!decision.proceeds()) { holdResume(current, decision, clock.instant()); return; }
        WorkflowEngine.EngineLaunch launch;
        try {
            launch = engine.prepare(row.definition(), row.input());
        } catch (RuntimeException failed) {
            recordStartFailure(row, now, failed);
            return;
        }
        InstanceRecord prepared;
        try {
            prepared = store.replace(
                    row.successor(now, InstanceStatus.STARTING, launch.engineInstanceId(), row.startAttempts(),
                            row.lastError(), null),
                    row.version(), "reconciler.prepared", InstanceService.RUNTIME_ACTOR);
        } catch (StaleVersionException moved) {
            // An operator changed the row while the engine was prepared (for example a cancel, ADR 0019, amendment 4).
            // The prepared engine instance is never started; ask the engine to remove it as the start path does.
            try {
                if (!launch.discard()) {
                    WorkflowLog.about(row.id(), null,
                            () -> LOG.warnf("prepared engine instance %s for %s could not be discarded after a registry race",
                                    launch.engineInstanceId(), row.id()));
                }
            } catch (RuntimeException discardFailed) {
                WorkflowLog.about(row.id(), null,
                        () -> LOG.warnf(discardFailed, "could not discard prepared engine instance %s after a registry race",
                                launch.engineInstanceId()));
            }
            repairs.record("start", row.id().value(), "superseded", "row changed while prepared; not started");
            return;
        }
        // Preparing and persisting the engine id can block. Recheck authority, pending receipts, lifetime and
        // registry state before the first execution; leave a denied prepared instance pending for a later pass.
        if (!prepareResume(prepared, clock.instant())) return;
        var latest = store.find(prepared.tenant(), prepared.id()).orElseThrow();
        if (latest.status() != InstanceStatus.STARTING || latest.version() != prepared.version()
                || !Objects.equals(latest.engineInstanceId(), prepared.engineInstanceId())) return;
        decision = gateDecision(latest);
        if (!decision.proceeds()) { holdResume(latest, decision, clock.instant()); return; }
        repairLifetime(ref, clock.instant());
        latest = store.find(prepared.tenant(), prepared.id()).orElseThrow();
        if (latest.status() != InstanceStatus.STARTING || latest.version() != prepared.version()
                || !Objects.equals(latest.engineInstanceId(), prepared.engineInstanceId())) return;
        try {
            launch.start();
        } catch (RuntimeException failed) {
            recordStartFailure(prepared, now, failed);
            return;
        }
        repairs.record("start", row.id().value(), "started", "prepared by reconciler, engine id " + launch.engineInstanceId());
        sync.observe(launch.engineInstanceId(), EngineStatus.RUNNING, "started");
    }

    private void recordStartFailure(InstanceRecord row, Instant now, RuntimeException failed) {
        String error = simpleName(failed);
        store.replace(row.successor(now, InstanceStatus.STARTING, row.engineInstanceId(), row.startAttempts() + 1,
                error, null), row.version(), "reconciler.start.failed", InstanceService.RUNTIME_ACTOR);
        repairs.record("start", row.id().value(), "attempt-failed", error);
    }

    private void recordMissingEngineInstance(InstanceRecord row, Instant now) {
        store.replace(row.successor(now, InstanceStatus.STARTING, row.engineInstanceId(), row.startAttempts() + 1,
                "NoEngineInstance", null), row.version(), "reconciler.start.unconfirmed", InstanceService.RUNTIME_ACTOR);
        repairs.record("start", row.id().value(), "unconfirmed", "engine holds no instance for the recorded id");
    }

    private void fail(InstanceRecord row, Instant now, String why) {
        store.replace(row.successor(now, InstanceStatus.FAILED, row.engineInstanceId(), row.startAttempts(),
                row.lastError(), null), row.version(), "reconciler." + why, InstanceService.RUNTIME_ACTOR);
        repairs.record("start", row.id().value(), "failed", why + " attempts=" + row.startAttempts()
                + " last=" + row.lastError());
    }

    private Duration backoff(int attempts) {
        Duration backoff = settings.startBackoffBase.multipliedBy(1L << Math.min(attempts - 1, 10));
        return backoff.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff;
    }

    // ---- (vi) waits whose stored deadline has passed --------------------------------------------------------------

    private void deadlinesPassed(ReconcileReport report, Instant now) {
        waits.take((after, through) -> scan.waitDeadlinePage(now, settings.batchSize, after, through),
                ref -> examine(report, ref.id(), "deadline.examined", () -> repairDeadline(ref, now)));
    }

    private void repairDeadline(RegistryScan.Ref ref, Instant now) {
        InstanceRecord row = load(ref);
        if (row.status() != InstanceStatus.WAITING || row.waitDeadline() == null || row.waitDeadline().isAfter(now)) {
            return;
        }
        cancelOverdue(row, now, "deadline", "reconciler.deadline.no-engine-instance", "reconciler.deadline.passed",
                "deadline " + row.waitDeadline() + " passed");
    }

    // ---- (vi-b) instances past their maximum lifetime --------------------------------------------------------------

    private void lifetimesExceeded(ReconcileReport report, Instant now) {
        Optional<Instant> cutoff = settings.maxLifetime.map(now::minus);
        lifetimes.take((after, through) -> scan.lifetimePage(now, cutoff, settings.batchSize, settings.startingLifetimeEnabled,
                after, through), ref -> examine(report, ref.id(), "lifetime.examined", () -> repairLifetime(ref, now)));
    }

    /** Recheck both the original pin and any stricter current setting after acquiring the instance lock. */
    private void repairLifetime(RegistryScan.Ref ref, Instant now) {
        InstanceRecord row = load(ref);
        if (row.status() != InstanceStatus.STARTING && row.status() != InstanceStatus.RUNNING
                && row.status() != InstanceStatus.WAITING) return;
        if (row.status() == InstanceStatus.STARTING && !settings.startingLifetimeEnabled) return;
        Optional<Instant> pinned = scan.pinnedLifetime(ref.id());
        Optional<Instant> current = settings.maxLifetime.map(row.createdAt()::plus);
        Instant deadline = pinned.isEmpty() ? current.orElse(null)
                : current.isEmpty() || pinned.get().isBefore(current.get()) ? pinned.get() : current.get();
        if (deadline == null || deadline.isAfter(now)) return;
        if (row.status() == InstanceStatus.STARTING && row.engineInstanceId() == null) {
            store.replace(row.successor(now, InstanceStatus.CANCELLED, null, row.startAttempts(), row.lastError(), null),
                    row.version(), "reconciler.lifetime.exceeded", InstanceService.RUNTIME_ACTOR);
            repairs.record("lifetime", row.id().value(), "cancelled", "maximum lifetime deadline " + deadline + " exceeded before preparation");
            return;
        }
        if (row.status() == InstanceStatus.STARTING) {
            var view = here(row);
            if (endedInEngine(row, view)) return;
            // A missing local engine view cannot prove another replica never accepted the start.
            store.replace(row.successor(now, InstanceStatus.CANCEL_REQUESTED, row.engineInstanceId(), row.startAttempts(),
                    row.lastError(), null), row.version(), "reconciler.lifetime.exceeded", InstanceService.RUNTIME_ACTOR);
            boolean accepted = cancelInEngine(row, view);
            repairs.record("lifetime", row.id().value(), accepted ? "cancel-requested" : "cancel-refused",
                    "maximum lifetime deadline " + deadline + " exceeded during start");
            return;
        }
        cancelOverdue(row, now, "lifetime", "reconciler.lifetime.no-engine-instance", "reconciler.lifetime.exceeded",
                "maximum lifetime deadline " + deadline + " exceeded");
    }

    private void cancelOverdue(InstanceRecord row, Instant now, String kind, String noEngineReason, String cancelReason,
                               String detail) {
        String engineId = row.engineInstanceId();
        Optional<WorkflowEngine.ActiveInstance> view = engineId == null ? Optional.empty()
                : here(row);
        if (endedInEngine(row, view)) return;
        if (view.isEmpty()) {
            if (engineId != null && !isHeldHere(row)) {
                // A different replica may still own this engine instance. Preserve the cancellation request
                // until that owner (or a later restore) can report its actual outcome.
                store.replace(row.successor(now, InstanceStatus.CANCEL_REQUESTED, engineId, row.startAttempts(),
                        row.lastError(), null), row.version(), cancelReason, InstanceService.RUNTIME_ACTOR);
                repairs.record(kind, row.id().value(), "awaiting-owner", detail + "; instance is not local");
                return;
            }
            store.replace(row.successor(now, InstanceStatus.FAILED, engineId, row.startAttempts(), row.lastError(), null),
                    row.version(), noEngineReason, InstanceService.RUNTIME_ACTOR);
            repairs.record(kind, row.id().value(), "failed", detail + " and the engine holds no instance");
            return;
        }
        // Record the request first: the engine's CANCELLED report then finds CANCEL_REQUESTED, not the old status.
        InstanceRecord requested = store.replace(
                row.successor(now, InstanceStatus.CANCEL_REQUESTED, engineId, row.startAttempts(), row.lastError(), null),
                row.version(), cancelReason, InstanceService.RUNTIME_ACTOR);
        boolean accepted = cancelInEngine(row, view);
        repairs.record(kind, row.id().value(), accepted ? "cancel-requested" : "cancel-refused", detail);
        if (!accepted) {
            WorkflowLog.about(requested.id(), null,
                    () -> LOG.warnf("engine refused the cancel of %s (%s); the cancel is re-sent by the next pass", requested.id(), kind));
        }
    }

    // ---- (ii) RUNNING and WAITING rows: resume restored instances, or follow the engine ---------------------------

    private void registryRows(ReconcileReport report, Instant now) {
        String cursor = "";
        while (true) {
            var page = scan.page(EnumSet.of(InstanceStatus.RUNNING, InstanceStatus.WAITING), cursor, settings.batchSize);
            if (page.isEmpty()) {
                return;
            }
            Set<String> elsewhere = holders.runElsewhere(page.stream().map(row -> row.ref().id()).toList());
            List<Runnable> work = new ArrayList<>();
            for (RegistryScan.OpenRow row : page) {
                RegistryScan.Ref ref = row.ref();
                cursor = ref.id();
                if (!tenantScope.test(ref.tenant()) || elsewhere.contains(ref.id())) {
                    continue;
                }
                if (isAsInEngine(row)) {
                    report.bump("running.examined");
                    continue;
                }
                work.add(() -> examine(report, ref.id(), "running.examined", () -> repairRegistryRow(report, ref, now, false)));
            }
            doAll(work);
            if (page.size() < settings.batchSize) {
                return;
            }
        }
    }

    /** After a restart every workflow has to be resumed, and most of that time is spent waiting for the database. */
    private void doAll(List<Runnable> work) {
        if (repairers == null || work.size() < 2) {
            work.forEach(Runnable::run);
            return;
        }
        RuntimeException failure = null;
        try {
            for (var done : repairers.invokeAll(work.stream().map(Executors::callable).toList())) {
                try {
                    done.get();
                } catch (ExecutionException failed) {
                    if (!(failed.getCause() instanceof RuntimeException cause)) throw new IllegalStateException(failed.getCause());
                    if (failure == null) failure = cause; else failure.addSuppressed(cause);
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("the process stops", stopped);
        }
        if (failure != null) throw failure;
    }

    /**
     * Whether the engine here goes on with the workflow and the registry says the same, so that there is nothing to repair. This
     * asks no database: most workflows wait for a long time, and each pass sees all of them.
     */
    private boolean isAsInEngine(RegistryScan.OpenRow row) {
        if (row.engineInstanceId() == null || lost.contains(row.engineInstanceId())) return false;
        try {
            return engine.activeInstance(new DefinitionRef(row.definitionId(), row.definitionVersion()), row.engineInstanceId())
                    .filter(view -> view.status() != EngineStatus.PENDING
                            && EngineStatusSync.steps(row.status(), view.status()).isEmpty())
                    .isPresent();
        } catch (RuntimeException failed) {
            return false; // The repair meets the same failure and reports it.
        }
    }

    private void repairRegistryRow(ReconcileReport report, RegistryScan.Ref ref, Instant now, boolean force) {
        InstanceRecord row = load(ref);
        if (row.status() != InstanceStatus.RUNNING && row.status() != InstanceStatus.WAITING) {
            return;
        }
        String engineId = row.engineInstanceId();
        if (engineId == null) {
            return;
        }
        Optional<WorkflowEngine.ActiveInstance> view = here(row);
        if (endedInEngine(row, view)) return;
        if (view.isEmpty()) {
            boolean isHeldHere = isHeldHere(row);
            if (!isHeldHere && !holders.runElsewhere(Set.of(row.id().value())).isEmpty()) return;
            // The engine reports RUNNING before it stores its first record of the workflow, so a crash can come in between.
            if (isHeldHere && scan.isPrepared(row.id().value())
                    && (!force && isRecent(row, now) || !startIsDue(row, now, force) || startAgain(row, now))) return;
            report.bump("absent");
            auditOnce("instance.absent", row.id().value(), "unknown-outcome", "status " + row.status()
                    + "; the engine holds no instance and its outcome is not recorded", now);
            return;
        }
        if (view.get().status() == EngineStatus.PENDING) {
            // Restored from Flow's tables and registered as active, but not started (WP-003, fact 1).
            // First ask whether the authority of the instance still holds (WP-102): a restored instance that runs under
            // a delegation grant continues only while the grant is usable. Anything but PROCEED keeps it from running.
            if(!prepareResume(row,now)) return;
            boolean wasHeld = isHeldForAuthority(row);
            // The epoch is written first, so the task that runs again sees the new value.
            long epoch = repairs.incrementResumeEpoch(row.id().value());
            // Epoch persistence can block after the earlier gate/deadline check. Never start on that stale decision.
            if (!recheckAfterResumeEpoch(row)) return;
            boolean started = engine.startRestored(row.definition(), engineId);
            repairs.record("resume", row.id().value(), started ? "resumed" : "refused", "resume epoch " + epoch);
            if (started && wasHeld) {
                sync.observe(engineId, EngineStatus.RUNNING, "reauthorized");
            }
            return;
        }
        sync.observe(engineId, view.get().status(), "polled");
    }

    /** Identity is checked before and after receipt I/O, and neither a partial batch nor an error releases work. */
    private boolean prepareResume(InstanceRecord row,Instant now) {
        var decision=gateDecision(row);
        if(!decision.proceeds()) { holdResume(row,decision,now);return false; }
        try {
            if(!checkpoints.prepare(row)) {
                holdForAuthority(row,new ResumeGate.Decision(ResumeGate.Outcome.UNAVAILABLE,"checkpoint.receipt.pending"),now);
                return false;
            }
            var current=store.find(row.tenant(),row.id()).orElseThrow();
            if(!resumable(row,current)) return false;
            decision=gateDecision(current); // The receipt audit/storage work may have outlasted the prior grant check.
            if(!decision.proceeds()) { holdResume(current,decision,clock.instant());return false; }
            // Deadline scans are bounded and may not have reached this row. Enforce its own deadlines after the
            // potentially blocking authority and checkpoint work, before starting the restored engine instance.
            var ref = new RegistryScan.Ref(row.id().value(), row.tenant());
            repairDeadline(ref, clock.instant());
            repairLifetime(ref, clock.instant());
            return resumable(row,store.find(row.tenant(),row.id()).orElseThrow()); // Cancellation may race the authority read too.
        } catch(RuntimeException failed) {
            WorkflowLog.about(row.id(), null,
                    () -> LOG.warnf("receipt restore gate failed for instance %s (%s); the instance is not resumed",row.id(),simpleName(failed)));
            holdForAuthority(row,new ResumeGate.Decision(ResumeGate.Outcome.UNAVAILABLE,"checkpoint.receipt.unavailable"),now);
            return false;
        }
    }

    /** Recheck after the independently committed epoch write, which may have blocked on the registry row. */
    private boolean recheckAfterResumeEpoch(InstanceRecord expected) {
        var ref = new RegistryScan.Ref(expected.id().value(), expected.tenant());
        try {
            var current = store.find(expected.tenant(), expected.id()).orElseThrow();
            if (!resumable(expected, current)) return false;
            var pinned = scan.pinnedLifetime(ref.id());
            // The lifetime lookup blocked. Re-read state and authority before using either result.
            current = store.find(expected.tenant(), expected.id()).orElseThrow();
            if (!resumable(expected, current)) return false;
            var decision = gateDecision(current);
            if (!decision.proceeds()) { holdResume(current, decision, clock.instant()); return false; }
            // A cancellation may have committed while the authority check blocked.
            current = store.find(expected.tenant(), expected.id()).orElseThrow();
            if (!resumable(expected, current)) return false;
            decision = gateDecision(current); // The state read may itself outlast authority.
            if (!decision.proceeds()) { holdResume(current, decision, clock.instant()); return false; }
            // The authority check may block too. Judge both retained wait and lifetime limits after it returns.
            Instant now = clock.instant();
            boolean waitExpired = current.status() == InstanceStatus.WAITING && current.waitDeadline() != null
                    && !current.waitDeadline().isAfter(now);
            boolean lifetimeExpired = pinned.filter(deadline -> !deadline.isAfter(now)).isPresent()
                    || (settings.maxLifetime.isPresent()
                    && !current.createdAt().plus(settings.maxLifetime.orElseThrow()).isAfter(now));
            if (waitExpired || lifetimeExpired) {
                if (waitExpired) repairDeadline(ref, now);
                if (lifetimeExpired) repairLifetime(ref, now);
                return false;
            }
            return true;
        } catch (RuntimeException failed) {
            WorkflowLog.about(expected.id(), null,
                    () -> LOG.warnf("post-epoch restore gate failed for instance %s (%s); the instance is not resumed",
                            expected.id(), simpleName(failed)));
            return false;
        }
    }

    private static boolean resumable(InstanceRecord expected,InstanceRecord current) {
        return Set.of(InstanceStatus.STARTING,InstanceStatus.RUNNING,InstanceStatus.WAITING).contains(current.status())
                && Objects.equals(expected.engineInstanceId(),current.engineInstanceId()) && expected.definition().equals(current.definition())
                && expected.owner().equals(current.owner());
    }

    private void holdResume(InstanceRecord row,ResumeGate.Decision decision,Instant now) {
        if(row.status()==InstanceStatus.STARTING && decision.outcome()==ResumeGate.Outcome.REAUTHORIZATION_REQUIRED) {
            // A prepared but never-started instance cannot transition STARTING -> WAITING. Its identity authority
            // is already held by the identity gate; keep the registry phase and refuse the first execution.
            auditOnce("start",row.id().value(),"held","authority unavailable before first execution: "+decision.reason(),now);
        } else holdForAuthority(row,decision,now);
    }

    /** The gate's answer; a gate that throws is UNAVAILABLE, so the instance does not run. */
    private ResumeGate.Decision gateDecision(InstanceRecord row) {
        try {
            return gate.check(row);
        } catch (RuntimeException failed) {
            WorkflowLog.about(row.id(), null,
                    () -> LOG.warnf("resume gate failed for instance %s (%s); the instance is not resumed now", row.id(),
                            simpleName(failed)));
            return new ResumeGate.Decision(ResumeGate.Outcome.UNAVAILABLE, "gate.failed");
        }
    }

    /**
     * The instance must not run. For REAUTHORIZATION_REQUIRED the registry says so: a RUNNING row moves to WAITING, and
     * a history row with the reason {@value #REASON_REAUTHORIZATION} is written once (it reaches the task view and the
     * inspect output). The wait gets the usual deadline, so an instance that nobody re-authorizes is cancelled by the
     * deadline repair like any other wait. An UNAVAILABLE gate changes nothing and is reported once per audit window.
     */
    private void holdForAuthority(InstanceRecord row, ResumeGate.Decision decision, Instant now) {
        if (decision.outcome() == ResumeGate.Outcome.UNAVAILABLE) {
            auditOnce("resume", row.id().value(), "held", "authority unavailable: " + decision.reason(), now);
            return;
        }
        if (!isHeldForAuthority(row)) {
            Instant deadline = row.waitDeadline() != null ? row.waitDeadline() : now.plus(settings.waitDeadline);
            try {
                store.replace(row.successor(now, InstanceStatus.WAITING, row.engineInstanceId(), row.startAttempts(),
                        row.lastError(), deadline), row.version(), REASON_REAUTHORIZATION, InstanceService.RUNTIME_ACTOR);
            } catch (StaleVersionException moved) {
                LOG.debugf("instance %s changed while it was held for re-authorization; the next pass decides", row.id());
                return;
            }
        }
        auditOnce("resume", row.id().value(), "held", "re-authorization required: " + decision.reason(), now);
    }

    private boolean isHeldForAuthority(InstanceRecord row) {
        if (row.status() != InstanceStatus.WAITING) {
            return false;
        }
        java.util.List<HistoryEntry> history = store.history(row.id());
        return !history.isEmpty() && REASON_REAUTHORIZATION.equals(history.get(history.size() - 1).reason());
    }

    // ---- (iii) engine instances the registry does not know --------------------------------------------------------

    private void unregisteredEngineInstances(ReconcileReport report, Instant now) {
        for (DefinitionRef definition : engine.definitions()) {
            List<String> held = engine.activeInstanceIds(definition);
            Map<String, RegistryScan.Ref> registered = scan.byEngineInstanceIds(held);
            for (String engineId : held) {
                // One that begins right now can have got its row since the first look.
                Optional<RegistryScan.Ref> ref = Optional.ofNullable(registered.get(engineId))
                        .or(() -> scan.byEngineInstanceId(engineId));
                if (ref.isPresent()) {
                    attempt(report, ref.get().id(), () -> removeLeftover(report, ref.get(), definition, engineId));
                    continue;
                }
                report.bump("unregistered");
                auditOnce("engine.unregistered", engineId, "reported",
                        definition.definitionId() + "@" + definition.version()
                                + "; not cancelled: the engine instance carries no tenant or key", now);
            }
        }
    }

    /**
     * Removes a workflow that has ended and that the engine has brought back: the process stopped after the registry was told
     * and before the engine deleted its own records. With several replicas another one may be deleting them.
     */
    private void removeLeftover(ReconcileReport report, RegistryScan.Ref ref, DefinitionRef definition, String engineId) {
        if (lost.contains(engineId) || !tenantScope.test(ref.tenant()) || !isLeftover(ref, definition, engineId)) return;
        report.bump(withInstance(ref.id(), () -> {
            if (!isLeftover(ref, definition, engineId) || holders.claim(ref.id()) == Holders.Claim.ELSEWHERE) return;
            boolean removed = engine.end(definition, engineId);
            repairs.record("engine.leftover", ref.id(), removed ? "removed" : "refused",
                    "status " + load(ref).status() + "; the engine still had its records");
        }) ? "leftover.examined" : "busy");
    }

    private boolean isLeftover(RegistryScan.Ref ref, DefinitionRef definition, String engineId) {
        return engine.activeInstance(definition, engineId).filter(held -> held.status() == EngineStatus.PENDING).isPresent()
                && load(ref).status().isTerminal();
    }

    // ---- (iv) CANCEL_REQUESTED rows that are not confirmed --------------------------------------------------------

    private void stuckCancels(ReconcileReport report, Instant now) {
        Instant stale = now.minus(settings.cancelReissueAfter);
        cancels.take((after, through) -> scan.stalePage(InstanceStatus.CANCEL_REQUESTED, stale, settings.batchSize, after, through),
                ref -> examine(report, ref.id(), "cancel.examined", () -> repairCancel(ref, now, false)));
    }

    private void repairCancel(RegistryScan.Ref ref, Instant now, boolean force) {
        InstanceRecord row = load(ref);
        if (row.status() != InstanceStatus.CANCEL_REQUESTED) {
            return;
        }
        if (!force && !row.updatedAt().isBefore(now.minus(settings.cancelReissueAfter))) {
            return;
        }
        String engineId = row.engineInstanceId();
        if (engineId == null) {
            // Not reachable for rows written since ADR 0019 amendment 4 (issue #24): a cancel of a row with no engine
            // id goes straight to CANCELLED. Kept for rows that were already CANCEL_REQUESTED without an engine id.
            auditOnce("cancel.unconfirmed", row.id().value(), "no-engine-instance",
                    "cancel requested before the engine id was recorded", now);
            return;
        }
        Optional<WorkflowEngine.ActiveInstance> view = here(row);
        if (endedInEngine(row, view)) return;
        if (view.filter(held -> ENDED.contains(held.status())).isPresent()) {
            sync.observe(engineId, view.get().status(), "polled");
            return;
        }
        String held = view.map(instance -> "engine status " + instance.status()).orElse("the engine holds no instance");
        if (view.isPresent() ? cancelInEngine(row, view) : endInEngine(row, view)) {
            repairs.record("cancel", row.id().value(), "reissued", held);
            return;
        }
        if (view.isPresent()) {
            auditOnce("cancel", row.id().value(), "refused", held, now);
            return;
        }
        if (isOnlyHere(row, view) && !engine.hasDefinition(row.definition())) {
            // Without its definition the workflow cannot go on, neither now nor after a restart.
            sync.observe(engineId, EngineStatus.CANCELLED, "absent");
            repairs.record("cancel", row.id().value(), "ended", "the engine has no definition of it");
            return;
        }
        // Test-only: an exact receipt proves guarded checkpoint removal, but not absence of a remote owner.
        if (receiptRecoveryEnabled && testReceiptRecovery.recover(row.tenant(), row.id(), application.get().id())) return;
        // Without enabled receipt evidence, only the engine's own report may complete the cancel (ADR 0019).
        auditOnce("cancel.unconfirmed", row.id().value(), "awaiting-engine-report",
                held + "; CANCELLED waits for its report", now);
    }

    /**
     * Cancels the workflow in the engine. The engine refuses this for a workflow that it has not started since the last
     * restart, or that it does not hold. Such a workflow is ended without a start.
     */
    private boolean cancelInEngine(InstanceRecord row, Optional<WorkflowEngine.ActiveInstance> view) {
        return engine.cancel(row.definition(), row.engineInstanceId()) || endInEngine(row, view);
    }

    /** Ends the workflow without a start, if it surely runs nowhere. */
    private boolean endInEngine(InstanceRecord row, Optional<WorkflowEngine.ActiveInstance> view) {
        return isOnlyHere(row, view) && engine.end(row.definition(), row.engineInstanceId());
    }

    /**
     * Whether this workflow surely has not ended and does not run anywhere. It may run if the engine holds it and has started
     * it, or if there are other replicas. It may have ended if the engine does not hold it and nothing says how it ended.
     */
    private boolean isOnlyHere(InstanceRecord row, Optional<WorkflowEngine.ActiveInstance> view) {
        return isHeldHere(row) && (view.isPresent() ? view.get().status() == EngineStatus.PENDING
                : scan.engineEnd(row.id().value()).isEmpty());
    }

    /**
     * Completes the row of a workflow that the engine has ended without telling the registry: the process stopped in
     * between, or the registry could not be written. The engine records the end when it deletes its own records, so this is
     * only asked for a workflow that the engine does not hold or has not started.
     */
    private boolean endedInEngine(InstanceRecord row, Optional<WorkflowEngine.ActiveInstance> view) {
        if (row.engineInstanceId() == null || view.filter(held -> held.status() != EngineStatus.PENDING).isPresent()) {
            return false;
        }
        Optional<EngineStatus> end = scan.engineEnd(row.id().value()).flatMap(EngineEnd::status);
        if (end.isEmpty()) return false;
        if (sync.observe(row.engineInstanceId(), end.get(), "recorded") == EngineStatusSync.Result.CHANGED) {
            repairs.record("end", row.id().value(), end.get().name().toLowerCase(java.util.Locale.ROOT),
                    "ended while the registry said " + row.status());
        }
        return true;
    }

    // ---- (v) agent runs without a live process --------------------------------------------------------------------

    private void agentRuns(ReconcileReport report, Instant now) {
        // These runs stay as they are, so each pass takes the next ones. Otherwise the first page would hide all others.
        var page = scan.agentRunsWithoutLiveLease(now, agentCursor, settings.batchSize);
        agentCursor = page.size() < settings.batchSize ? "" : page.getLast().taskId();
        for (RegistryScan.AgentRun run : page) {
            AgentRunPolicy.Decision decision = AgentRunPolicy.decide(run.bridge(), false);
            report.bump("agent." + decision.name().toLowerCase());
            auditOnce("agent.run", run.taskId(), decision.name().toLowerCase(),
                    "status " + run.status() + ", bridge " + run.bridge()
                            + (decision == AgentRunPolicy.Decision.RESTART_BY_RECONCILER
                                    ? "; no restarter is registered (WP-201)" : ""), now);
        }
    }

    // ---- all rows of one kind, in turn ----------------------------------------------------------------------------

    /** Reads the rows behind {@code after}, up to and with {@code through}. Null is no limit. */
    private interface Pages<R> {
        List<R> read(R after, R through);
    }

    /**
     * Goes through all rows of one kind. Some stay there however often they are examined, so a pass that runs out of time
     * leaves the rest to the next one, which begins with it. Otherwise the first rows would hide all others.
     */
    private final class Turn<R> {
        private final Function<R, RegistryScan.Ref> ref;
        /** The last row that was examined. Null: the next pass begins with the first one. */
        private R last;

        private Turn(Function<R, RegistryScan.Ref> ref) {
            this.ref = ref;
        }

        /** Examines all rows, but no more than one batch after a quarter of the interval. */
        synchronized void take(Pages<R> pages, Consumer<RegistryScan.Ref> examine) {
            long begin = System.nanoTime(), time = settings.interval.toNanos() / 4;
            R first = last;
            boolean again = first == null;
            int examined = 0;
            while (true) {
                List<R> page = pages.read(last, again ? first : null);
                for (R row : page) {
                    if (examined >= settings.batchSize && System.nanoTime() - begin >= time) return;
                    last = row;
                    if (tenantScope.test(ref.apply(row).tenant())) {
                        examined++;
                        examine.accept(ref.apply(row));
                    }
                }
                if (page.size() < settings.batchSize) {
                    last = null;
                    if (again) return;
                    again = true;
                }
            }
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private InstanceRecord load(RegistryScan.Ref ref) {
        return store.find(ref.tenant(), Ulid.parse(ref.id()))
                .orElseThrow(() -> new IllegalStateException("registry row " + ref.id() + " vanished during a pass"));
    }

    private void auditOnce(String kind, String subject, String outcome, String detail, Instant now) {
        if (!repairs.recordedSince(kind, subject, now.minus(AUDIT_WINDOW))) {
            repairs.record(kind, subject, outcome, detail);
        }
    }

    /** One repair of a pass. If the database does not answer, already the lock fails, and that ends the pass. */
    private void examine(ReconcileReport report, String instanceId, String examined, Runnable repair) {
        report.bump(withInstance(instanceId, () -> hasPlace(report), () -> attempt(report, instanceId, repair)) ? examined : "busy");
    }

    /**
     * Takes a place and waits for it. Otherwise clients that keep starting workflows would keep those from going on that the last
     * process left behind.
     */
    private boolean hasPlace(ReconcileReport report) {
        if (report.noPlaces) return coordinationBudget.tryAcquire();
        boolean taken = coordinationBudget.tryAcquire(PLACE_TIMEOUT);
        if (!taken) report.noPlaces = true;
        return taken;
    }

    /** A workflow whose repair fails must not keep all others from being repaired. The next pass tries it again. */
    private static void attempt(ReconcileReport report, String instanceId, Runnable repair) {
        try {
            repair.run();
        } catch (RuntimeException failed) {
            report.bump("failed");
            WorkflowLog.about(instanceId, null,
                    () -> LOG.errorf(failed, "lifecycle reconciler: the repair of %s failed; the next pass tries it again", instanceId));
        }
    }

    /**
     * Runs the work under the advisory lock of the instance. Returns false when another reconciler holds the lock. The
     * lock lives on its own connection; the work takes its own connections, so the lock never blocks the work.
     */
    private boolean withInstance(String instanceId, Runnable work) {
        return withInstance(instanceId, () -> coordinationBudget.tryAcquire(), work);
    }

    private boolean withInstance(String instanceId, BooleanSupplier place, Runnable work) {
        if (coordinationBudget != null && !place.getAsBoolean()) return false;
        try {
            Optional<AdvisoryLock> lock;
            try {
                lock = AdvisoryLock.tryAcquire(dataSource, "instance:" + instanceId);
            } catch (SQLException e) {
                throw new StoreUnavailableException("the registry database failed while taking a repair lock", e);
            }
            if (lock.isEmpty()) return false;
            try (AdvisoryLock held = lock.get()) {
                work.run();
                return true;
            } catch (SQLException e) {
                throw new StoreUnavailableException("the registry database failed while releasing a repair lock", e);
            }
        } finally {
            if (coordinationBudget != null) coordinationBudget.release();
        }
    }

    private static String simpleName(RuntimeException failed) {
        String name = failed.getClass().getSimpleName();
        return name.isEmpty() ? failed.getClass().getName() : name;
    }

    /** A session-level Postgres advisory lock on a dedicated connection (released on close). */
    static final class AdvisoryLock implements AutoCloseable {

        private final Connection connection;
        private final long key;

        private AdvisoryLock(Connection connection, long key) {
            this.connection = connection;
            this.key = key;
        }

        static Optional<AdvisoryLock> tryAcquire(DataSource dataSource, String name) throws SQLException {
            long key = key(name);
            Connection connection = dataSource.getConnection();
            boolean acquired = false;
            try (PreparedStatement statement = connection.prepareStatement("select pg_try_advisory_lock(?)")) {
                statement.setLong(1, key);
                try (ResultSet rs = statement.executeQuery()) {
                    rs.next();
                    acquired = rs.getBoolean(1);
                }
                return acquired ? Optional.of(new AdvisoryLock(connection, key)) : Optional.empty();
            } finally {
                if (!acquired) {
                    connection.close();
                }
            }
        }

        @Override
        public void close() throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement("select pg_advisory_unlock(?)")) {
                statement.setLong(1, key);
                statement.executeQuery().close();
            } finally {
                connection.close();
            }
        }

        static long key(String name) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
                return ByteBuffer.wrap(digest, 0, 8).getLong();
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is required by every Java platform", impossible);
            }
        }
    }
}
