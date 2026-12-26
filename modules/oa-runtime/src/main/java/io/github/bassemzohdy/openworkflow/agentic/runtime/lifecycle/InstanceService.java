package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Starts and reads workflow instances (ADR 0019, Start and Query). It is the only writer of the registry's lifecycle
 * status on the start path; the engine is an executor it calls.
 *
 * <p>Start, in order:
 * <ol>
 *   <li>Insert the row in status STARTING, unless the tenant and key already have one. Commit. A repeated key returns
 *       the existing row and nothing else happens, so two identical concurrent requests start one engine instance.</li>
 *   <li>Prepare the engine instance and record its id on the row. The id is stored before the engine runs anything.</li>
 *   <li>Start the engine instance. Return when it is accepted, never when it finishes. Record RUNNING.</li>
 * </ol>
 * A failure in step 2 or 3 is recorded as a start attempt: the row stays STARTING, with the attempt count and the
 * class name of the error. The reconciler ({@link Reconciler}) finds such rows and repairs them.
 *
 * <p>The engine's observer ({@link EngineStatusSync}) can move the row while this service is still in step 3, because
 * the engine may finish or wait before {@code start()} returns. When the row has moved, this service keeps the state
 * the observer recorded and does not overwrite it (WP-105c).
 */
@ApplicationScoped
public class InstanceService {

    /** The actor of changes that the runtime makes by itself. */
    public static final Subject RUNTIME_ACTOR = new Subject(SubjectKind.SERVICE, "agentic-runtime");

    /** Keys that the platform makes itself, for retries, events and planned times. */
    private static final Pattern OWN_KEY = Pattern.compile("(retry|event|schedule)-[0-9a-f]{64}");

    static final String REASON_REQUESTED = "start.requested";
    static final String REASON_PREPARED = "engine.instance.prepared";
    static final String REASON_ACCEPTED = "engine.start.accepted";
    static final String REASON_START_FAILED = "engine.start.failed";
    /** The reason of the new instance's first history row when an operator retries a FAILED instance (amendment 3). */
    static final String REASON_RETRIED = "operator.retry";

    /** Prefix of the idempotency key that a retry creates, followed by a SHA-256 hex digest. */
    static final String RETRY_KEY_PREFIX = "retry-";

    private static final Logger LOG = Logger.getLogger(InstanceService.class);

    private final InstanceStore store;
    private final WorkflowEngine engine;
    private final LifecycleFaults faults;
    private final Clock clock;
    private final UlidGenerator ids;
    @Inject PersistenceCommitGate checkpoints;
    // Explicit non-CDI callers retain their supplied/test behavior; the application injects the identity gate.
    @Inject ResumeGate startAuthority = ResumeGate.ALLOW;
    @Inject Backpressure backpressure = () -> false;
    @Inject WorkflowTracing tracing = WorkflowTracing.off();
    private final LifecycleSettings lifetimeSettings;
    private final DataSource launchLocks;
    private final StartAdmission admission;
    private record StartKey(String tenant, String key) {}
    private final ConcurrentHashMap<StartKey, CompletableFuture<InstanceRecord>> pending = new ConcurrentHashMap<>();

    @Inject
    public InstanceService(InstanceStore store, WorkflowEngine engine, LifecycleFaults faults, LifecycleSettings settings,
                           DataSource launchLocks, StartAdmission admission) {
        this(store, engine, faults, Clock.systemUTC(), UlidGenerator.shared(), settings,
                Objects.requireNonNull(launchLocks, "launchLocks"), admission);
    }

    /** Explicit callers without a configured limit retain the documented unbounded default. */
    public InstanceService(InstanceStore store, WorkflowEngine engine, LifecycleFaults faults) {
        this(store, engine, faults, Clock.systemUTC(), UlidGenerator.shared(), LifecycleSettings.defaults(), locksFor(store));
    }

    /** Explicit composition with a current-authority gate; production CDI supplies the same gate automatically. */
    public InstanceService(InstanceStore store, WorkflowEngine engine, LifecycleFaults faults, ResumeGate gate) {
        this(store, engine, faults);
        this.startAuthority = Objects.requireNonNull(gate, "gate");
    }

    InstanceService(InstanceStore store, WorkflowEngine engine, LifecycleFaults faults, Clock clock,
                    UlidGenerator ids, LifecycleSettings settings) {
        this(store, engine, faults, clock, ids, settings, locksFor(store));
    }

    InstanceService(InstanceStore store, WorkflowEngine engine, LifecycleFaults faults, Clock clock,
                    UlidGenerator ids, LifecycleSettings settings, DataSource launchLocks) {
        this(store, engine, faults, clock, ids, settings, launchLocks, new StartAdmission(4));
    }

    InstanceService(InstanceStore store, WorkflowEngine engine, LifecycleFaults faults, Clock clock,
                    UlidGenerator ids, LifecycleSettings settings, DataSource launchLocks, StartAdmission admission) {
        this.store = Objects.requireNonNull(store, "store");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.faults = Objects.requireNonNull(faults, "faults");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.lifetimeSettings = Objects.requireNonNull(settings, "settings");
        this.launchLocks = launchLocks;
        this.admission = Objects.requireNonNull(admission, "admission");
    }

    /**
     * The service in whose name a workflow runs that no caller of the API started.
     *
     * @throws IllegalArgumentException the id belongs to the platform, which owns no workflow
     */
    public static Subject serviceOwner(String id) {
        Subject owner = new Subject(SubjectKind.SERVICE, id);
        if (owner.equals(RUNTIME_ACTOR) || id.startsWith("system:")) {
            throw new IllegalArgumentException("the platform itself owns no workflow");
        }
        return owner;
    }

    /** Whether only the platform uses such a key. With it a caller could take the place of a start that is still to come. */
    public static boolean isOwnKey(String idempotencyKey) {
        return OWN_KEY.matcher(idempotencyKey).matches();
    }

    private static DataSource locksFor(InstanceStore store) {
        return store instanceof JdbcInstanceStore jdbc ? jdbc.lockDataSource() : null;
    }

    /**
     * Starts an instance, or returns the one that the same idempotency key already created.
     *
     * @throws DefinitionNotFoundException    if the engine does not hold the pinned definition; no row is created
     * @throws IdempotencyKeyReusedException  if the key was used for a different request
     * @throws StoreUnavailableException      if the registry cannot be written; the outcome is then unknown
     */
    public StartResult start(StartRequest request) {
        return start(request, null);
    }

    /**
     * As {@link #start(StartRequest)}. When this call creates the row, {@code onCreate} runs in the same transaction as
     * the insert (see {@link InstanceStore#insertIfAbsent(InstanceRecord, String, InstanceStore.InsertHook)}); if it
     * fails, no instance is created. It does not run when the key already had a row.
     */
    public StartResult start(StartRequest request, InstanceStore.InsertHook onCreate) {
        Objects.requireNonNull(request, "request");
        return start(request, REASON_REQUESTED, request.owner(), onCreate);
    }

    /**
     * As {@link #start(StartRequest, InstanceStore.InsertHook)}, for a start that somebody other than the owner caused.
     *
     * @param reason why the instance starts, for its first history row
     * @param cause  who caused the start; the actor of that row
     */
    public StartResult start(StartRequest request, String reason, Subject cause, InstanceStore.InsertHook onCreate) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cause, "cause");
        return startAs(request, reason, cause, onCreate);
    }

    /**
     * Retries a FAILED instance by creating a new instance linked to it (ADR 0019, amendment 3, issue #23). The new row
     * keeps the tenant, owner, definition, pinned version and input of the failed one, gets its own ULID, and records
     * the failed instance in {@code retried_from}. The failed row is not changed. Then the new instance is started
     * through {@link #start}.
     *
     * <p>The key of the new instance is derived from the operation's Idempotency-Key ({@link #retryKey}). A repeat of
     * the same call finds the row its first call created, and nothing starts again. At most one retry of a failed
     * instance may be non-terminal: while one is live, a retry with another key is refused.
     *
     * @param failed        the instance, in status FAILED, as read in the caller's tenant
     * @param operator      the subject that asked for the retry; the actor of the new instance's first history row
     * @param operationKey  the Idempotency-Key header of the operation call
     * @throws LiveRetryExistsException      another retry of this instance is not terminal; nothing is created
     * @throws DefinitionNotFoundException   the engine does not hold the pinned definition; nothing is created
     * @throws IdempotencyKeyReusedException the derived key was used for a different request
     */
    public StartResult retryFailed(InstanceRecord failed, Subject operator, String operationKey) {
        Objects.requireNonNull(failed, "failed");
        Objects.requireNonNull(operator, "operator");
        Objects.requireNonNull(operationKey, "operationKey");
        if (failed.status() != InstanceStatus.FAILED) {
            throw new IllegalArgumentException("only a FAILED instance is retried by a new instance");
        }
        String key = retryKey(operationKey, failed.id());
        StartRequest request = new StartRequest(failed.tenant(), failed.owner(), failed.definition(), failed.input(),
                key, failed.id());
        Optional<InstanceRecord> same = store.findByKey(failed.tenant(), key);
        if (same.isPresent()) {
            requireSameStart(same.get(), request);
            return new StartResult(same.get(), false);
        }
        if (store.liveRetryOf(failed.tenant(), failed.id()).isPresent()) {
            throw new LiveRetryExistsException(failed.id());
        }
        return startAs(request, REASON_RETRIED, operator, null);
    }

    /**
     * The idempotency key of the retry that one operation call creates: {@code retry-} and the SHA-256 hex digest of the
     * failed instance id and the call's key. The digest keeps the key within the key rule (70 characters), and the same
     * call on the same instance always gives the same key.
     */
    static String retryKey(String operationKey, Ulid failedId) {
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(failedId, "failedId");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("retry|" + failedId.value() + "|" + operationKey).getBytes(StandardCharsets.UTF_8));
            return RETRY_KEY_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", impossible);
        }
    }

    /** The tenant-wide key must never release another owner's existing instance. */
    private static void requireSameStart(InstanceRecord existing, StartRequest request) {
        if (!existing.owner().equals(request.owner()) || !existing.requestFingerprint().equals(request.fingerprint())) {
            throw new IdempotencyKeyReusedException(existing.id());
        }
    }

    /** From the limit of the definition or the one of the deployment, whichever is shorter. */
    private Optional<Instant> deadline(InstanceRecord row) {
        return Stream.of(engine.timeLimit(row.definition()), lifetimeSettings.maxLifetime).flatMap(Optional::stream)
                .min(Comparator.naturalOrder())
                // PostgreSQL stores microseconds: round down so persistence never extends the configured bound.
                .map(limit -> row.createdAt().plus(limit).truncatedTo(ChronoUnit.MICROS));
    }

    /** The original limit commits with the new instance and the caller's authority hook. */
    private InstanceStore.InsertHook pinLifetime(InstanceRecord candidate, InstanceStore.InsertHook delegate) {
        Instant deadline = deadline(candidate).orElse(null);
        if (deadline == null) return delegate;
        return (connection, instanceId) -> {
            if (!candidate.id().equals(instanceId)) throw new IllegalStateException("lifetime instance differs");
            try (var statement = connection.prepareStatement("insert into task.instance_lifetime(instance_id,deadline) values (?,?)")) {
                statement.setString(1, instanceId.value());
                statement.setTimestamp(2, java.sql.Timestamp.from(deadline));
                statement.executeUpdate();
            }
            if (delegate != null) delegate.afterInsert(connection, instanceId);
        };
    }

    private StartResult startAs(StartRequest request, String reason, Subject actor,
                                InstanceStore.InsertHook onCreate) {
        var key = new StartKey(request.tenant(), request.idempotencyKey());
        var mine = new CompletableFuture<InstanceRecord>();
        var existing = pending.putIfAbsent(key, mine);
        if (existing != null) return awaitPending(request, existing);
        try {
            if (backpressure.refusesNewWork() || !admission.tryAcquire()) {
                Optional<InstanceRecord> same = store.findByKey(request.tenant(), request.idempotencyKey());
                if (same.isPresent()) {
                    requireSameStart(same.get(), request);
                    mine.complete(same.get());
                    return new StartResult(same.get(), false);
                }
                throw new StartCapacityException();
            }
            try { return tracing.start(() -> startAdmitted(request, reason, actor, onCreate, mine)); }
            finally { admission.release(); }
        } catch (RuntimeException | Error failed) {
            mine.completeExceptionally(failed);
            throw failed;
        } finally {
            pending.remove(key, mine);
        }
    }

    private StartResult awaitPending(StartRequest request, CompletableFuture<InstanceRecord> future) {
        InstanceRecord row;
        try { row = future.get(); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted while awaiting the existing start");
        } catch (ExecutionException failed) {
            // A conflicting leader may have found an already committed row belonging to this caller.
            var same = store.findByKey(request.tenant(), request.idempotencyKey());
            if (same.isPresent()) { requireSameStart(same.get(), request); return new StartResult(same.get(), false); }
            if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failed.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("start coordination failed", failed.getCause());
        }
        row = store.find(row.tenant(), row.id()).orElse(row);
        requireSameStart(row, request);
        return new StartResult(row, false);
    }

    private StartResult startAdmitted(StartRequest request, String reason, Subject actor,
                                      InstanceStore.InsertHook onCreate, CompletableFuture<InstanceRecord> pendingResult) {
        if (checkpoints != null && !checkpoints.status().healthy()) {
            Optional<InstanceRecord> same = store.findByKey(request.tenant(), request.idempotencyKey());
            if (same.isPresent()) {
                requireSameStart(same.get(), request);
                pendingResult.complete(same.get());
                return new StartResult(same.get(), false);
            }
            checkpoints.requireAvailable();
        }
        if (!engine.hasDefinition(request.definition())) {
            throw new DefinitionNotFoundException(request.definition());
        }
        InstanceRecord candidate = InstanceRecord.starting(ids.next(), request, now());
        InstanceStore.Insertion insertion = store.insertIfAbsent(candidate, reason, actor,
                tracing.store(pinLifetime(candidate, onCreate)));
        InstanceRecord row = insertion.record();
        if (!insertion.created()) {
            requireSameStart(row, request);
            pendingResult.complete(row);
            return new StartResult(row, false);
        }
        pendingResult.complete(row);
        faults.hit(LifecycleFaults.AFTER_INSERT);
        if (launchLocks == null) return launch(row, request); // In-memory explicit callers have no database reconciler.
        try {
            var lock = Reconciler.AdvisoryLock.tryAcquire(launchLocks, "instance:" + row.id().value());
            if (lock.isEmpty()) return new StartResult(store.find(row.tenant(), row.id()).orElse(row), true);
            try (var held = lock.orElseThrow()) {
                InstanceRecord current = store.find(row.tenant(), row.id()).orElseThrow();
                // A reconciler may have acquired the lock immediately after the insert and already acted.
                if (current.version() != row.version() || current.status() != InstanceStatus.STARTING)
                    return new StartResult(current, true);
                return launch(current, request);
            }
        } catch (SQLException e) {
            throw new StoreUnavailableException("the registry database failed while coordinating a start", e);
        }
    }

    /** The instance with this id in this tenant. Reads only the registry, never the engine's tables. */
    public Optional<InstanceRecord> get(String tenant, Ulid id) {
        return store.find(tenant, id);
    }

    /** The lifecycle history of an instance, oldest first. */
    public List<HistoryEntry> history(Ulid id) {
        return store.history(id);
    }

    private StartResult launch(InstanceRecord row, StartRequest request) {
        // A committed registry row is not authority to execute if its grant changed during insertion.
        if (!currentStartAuthority(row) || !startingLifetimeCurrent(row)) return pendingStart(row);
        WorkflowEngine.EngineLaunch launch;
        try {
            launch = engine.prepare(request.definition(), request.input());
        } catch (RuntimeException e) {
            return new StartResult(recordStartFailure(row, e), true);
        }
        InstanceRecord prepared;
        try {
            prepared = store.replace(
                    row.successor(now(), InstanceStatus.STARTING, launch.engineInstanceId(), row.startAttempts(),
                            row.lastError(), row.waitDeadline()),
                    row.version(), REASON_PREPARED, RUNTIME_ACTOR);
        } catch (StaleVersionException moved) {
            // An operator changed the row while the engine was being prepared (WP-105d, a cancel). Do not start the
            // prepared instance; ask the engine to discard it so the cancellation does not leave an unregistered
            // pending instance behind.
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
            WorkflowLog.about(row.id(), null,
                    () -> LOG.infof("instance %s changed while its engine instance was prepared; not started", row.id()));
            return new StartResult(store.find(row.tenant(), row.id()).orElse(row), true);
        }
        faults.hit(LifecycleFaults.AFTER_PREPARE);
        // Preparation and registry persistence can block. A denied prepared engine remains pending for reconciliation.
        if (!currentStartAuthority(prepared)) return pendingStart(prepared);
        InstanceRecord current = store.find(prepared.tenant(), prepared.id()).orElseThrow();
        if (!samePendingStart(prepared,current)) return new StartResult(current,true);
        if (!currentStartAuthority(current)) return pendingStart(current);
        current = store.find(prepared.tenant(), prepared.id()).orElseThrow();
        if (!samePendingStart(prepared,current)) return new StartResult(current,true);
        if (!startingLifetimeCurrent(current)) return pendingStart(current);
        WorkflowLog.starting(prepared);
        try {
            launch.start();
        } catch (RuntimeException e) {
            return new StartResult(recordStartFailure(prepared, e), true);
        }
        faults.hit(LifecycleFaults.BEFORE_ACCEPT);
        InstanceRecord running = recordAccepted(prepared);
        return new StartResult(running, true);
    }

    /** The new row's original lifetime is pinned by this service in the same insert transaction. */
    private boolean startingLifetimeCurrent(InstanceRecord row) {
        return !lifetimeSettings.startingLifetimeEnabled || deadline(row).filter(deadline -> !now().isBefore(deadline)).isEmpty();
    }

    private boolean currentStartAuthority(InstanceRecord row) {
        try { return Objects.requireNonNull(startAuthority.check(row)).proceeds(); }
        catch (RuntimeException unavailable) {
            WorkflowLog.about(row.id(), null,
                    () -> LOG.warnf("start authority unavailable for instance %s (%s); execution is held", row.id(),
                            unavailable.getClass().getSimpleName()));
            return false;
        }
    }

    private StartResult pendingStart(InstanceRecord row) {
        return new StartResult(store.find(row.tenant(), row.id()).orElse(row), true);
    }

    private static boolean samePendingStart(InstanceRecord expected,InstanceRecord current) {
        return current.status()==InstanceStatus.STARTING && current.version()==expected.version()
                && Objects.equals(current.engineInstanceId(),expected.engineInstanceId());
    }

    /**
     * Records RUNNING for an accepted start. If the engine observer already moved the row, its state stands. The
     * returned record is the state this request accepted, so the response reports the acceptance (202, RUNNING).
     */
    private InstanceRecord recordAccepted(InstanceRecord prepared) {
        InstanceRecord next = prepared.successor(now(), InstanceStatus.RUNNING, prepared.engineInstanceId(),
                prepared.startAttempts(), null, prepared.waitDeadline());
        try {
            store.replace(next, prepared.version(), REASON_ACCEPTED, RUNTIME_ACTOR);
        } catch (StaleVersionException moved) {
            LOG.debugf("instance %s moved by the engine observer before the start was recorded", prepared.id());
        }
        return next;
    }

    private InstanceRecord recordStartFailure(InstanceRecord row, RuntimeException cause) {
        String error = cause.getClass().getSimpleName();
        if (error.isEmpty()) {
            error = cause.getClass().getName();
        }
        WorkflowLog.about(row.id(), null,
                () -> LOG.warnf(cause, "engine start attempt %d failed for instance %s", row.startAttempts() + 1, row.id()));
        InstanceRecord next = row.successor(now(), InstanceStatus.STARTING, row.engineInstanceId(),
                row.startAttempts() + 1, truncate(error), row.waitDeadline());
        try {
            return store.replace(next, row.version(), REASON_START_FAILED, RUNTIME_ACTOR);
        } catch (StaleVersionException moved) {
            // An operator may have cancelled the row meanwhile (ADR 0019, amendment 4): report the stored state.
            LOG.debugf("instance %s moved before the start failure was recorded", row.id());
            return store.find(row.tenant(), row.id()).orElse(next);
        }
    }

    private Instant now() {
        // Postgres keeps microseconds; truncating here makes the values read back equal to the values written.
        return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    private static String truncate(String text) {
        return text.length() <= InstanceRecord.MAX_ERROR_LENGTH
                ? text
                : text.substring(0, InstanceRecord.MAX_ERROR_LENGTH);
    }
}
