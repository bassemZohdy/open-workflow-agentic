package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CheckpointLock;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The lease of this process, and the workflows that it holds (WP-109, ADR 0042). One lease stands for all workflows of a
 * process. While the process renews it, no other one takes them. Afterwards another one can take each of them, and from
 * then on the database refuses whatever this process still wants to record for it.
 *
 * <p>With one replica a new process does not wait for the lease of the one before: it declares it ended.
 */
@ApplicationScoped
public class WorkflowHolders implements Holders {

    private static final Logger LOG = Logger.getLogger(WorkflowHolders.class);

    /**
     * Whether the lease of the process p is valid. While the database could not be reached, nobody could renew a lease. So a
     * process that comes back leaves the others the time of one more lease to come back, too. See {@link #setLeased}.
     */
    private static final String LEASED = """
            (p.expires_at > clock_timestamp() - case when p.expires_at <= ?::timestamptz then ? else 0 end * interval '1 millisecond')
            """;

    private enum Renewal { IN_TIME, LATE, REFUSED }

    /**
     * How long the start waits until the engine has restored the workflows. The application does not answer before that, not even
     * to a check whether it is alive.
     */
    @ConfigProperty(name = "agentic.reconciler.restore-before-start", defaultValue = "PT10S")
    Duration restoreBeforeStart = Duration.ofSeconds(10);
    /** When the engine asked for the first workflow, by the clock of this process. */
    private volatile Long restoring;

    private final DataSource dataSource;
    private final LifecycleSettings settings;
    private final Duration lease;
    private final Supplier<String> application;
    private final BooleanSupplier canRecord;
    private final UUID id;
    private final ScheduledExecutorService renewal = Executors.newSingleThreadScheduledExecutor(work -> {
        Thread thread = new Thread(work, "agentic-lease");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean replaced;
    /** When this process renewed its lease after that had expired, by the clock of the database. Null if that never happened. */
    private volatile OffsetDateTime cameBack;
    private volatile int returns;
    private volatile int stopped; // The lost workflows are stopped here up to this return.
    private volatile long validUntil = System.nanoTime(); // By the clock of this process, and never later than in the database.

    @Inject
    public WorkflowHolders(DataSource dataSource, LifecycleSettings settings,
                           @ConfigProperty(name = "agentic.replicas.lease", defaultValue = "PT30S") Duration lease,
                           Instance<WorkflowApplication> application, RuntimeProcess process, PersistenceCommitGate checkpoints) {
        this(dataSource, settings, lease, () -> application.get().id(), process.id(), () -> checkpoints.status().healthy());
    }

    /**
     * @param application the engine's name of the application, which is the same in all replicas
     * @param canRecord whether this process can record steps. After a lost checkpoint it cannot, until it is started again
     */
    public WorkflowHolders(DataSource dataSource, LifecycleSettings settings, Duration lease, Supplier<String> application,
                           UUID id, BooleanSupplier canRecord) {
        this.id = Objects.requireNonNull(id, "id");
        this.canRecord = Objects.requireNonNull(canRecord, "canRecord");
        this.application = Objects.requireNonNull(application, "application");
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.settings = Objects.requireNonNull(settings, "settings");
        if (lease.compareTo(Duration.ofSeconds(1)) < 0 || lease.compareTo(Duration.ofMinutes(10)) > 0) {
            throw new IllegalArgumentException("agentic.replicas.lease must be between one second and ten minutes");
        }
        this.lease = lease;
    }

    /** Identifies this process in the registry. */
    public UUID id() {
        return id;
    }

    /** Whether a newer process has declared this one ended. It then goes on with nothing. */
    public boolean isReplaced() {
        return replaced;
    }

    void begin(@Observes @Priority(1) StartupEvent start) {
        begin();
        long pause = lease.toMillis() / 3;
        renewal.scheduleWithFixedDelay(this::keepUp, pause, pause, TimeUnit.MILLISECONDS);
    }

    /** The reconciler ends lost sessions too, but not while it waits for one of their locks itself. */
    private void keepUp() {
        renew();
        if (settings.reconcilerEnabled) {
            try {
                endLostSessions();
            } catch (RuntimeException unavailable) {
                LOG.debugf(unavailable, "the sessions of lost processes could not be ended; the next attempt follows");
            }
        }
    }

    /** Records this process, before the engine restores or begins anything. */
    public void begin() {
        long begin = System.nanoTime();
        Transactions.inTransaction(dataSource, c -> {
            try (var insert = c.prepareStatement(
                    "insert into task.runtime_process (id, expires_at) values (?, clock_timestamp() + ? * interval '1 millisecond')")) {
                insert.setObject(1, id);
                insert.setLong(2, lease.toMillis());
                insert.executeUpdate();
            }
            if (!settings.multiReplica) {
                try (var end = c.prepareStatement(
                        "update task.runtime_process set ended_at = clock_timestamp() where ended_at is null and id <> ?")) {
                    end.setObject(1, id);
                    end.executeUpdate();
                }
            }
            try (var old = c.prepareStatement(
                    "delete from task.runtime_process where expires_at < clock_timestamp() - interval '1 day'")) {
                old.executeUpdate();
            }
            return null;
        });
        validUntil = begin + lease.toNanos();
    }

    /** After the engine has stopped, so that another process does not take what still runs here. */
    void end(@Observes @Priority(Integer.MAX_VALUE) ShutdownEvent stop) {
        end();
    }

    /** Lets other processes take what this one held, without a wait for the end of the lease. */
    public void end() {
        renewal.shutdownNow();
        try {
            Transactions.inTransaction(dataSource, c -> {
                try (var end = c.prepareStatement(
                        "update task.runtime_process set ended_at = clock_timestamp() where ended_at is null and id = ?")) {
                    end.setObject(1, id);
                    return end.executeUpdate();
                }
            });
        } catch (RuntimeException unavailable) {
            LOG.warnf("the lease of this process stays until it expires: %s", unavailable.getClass().getSimpleName());
        }
    }

    /**
     * A lease that has expired can be renewed: what another process took in the meantime is lost, and only that. A process that
     * can no longer record steps lets its lease expire if others can go on with its workflows.
     */
    public void renew() {
        if (settings.multiReplica && !canRecord.getAsBoolean()) {
            return;
        }
        long begin = System.nanoTime();
        try {
            Renewal answer = Transactions.inTransaction(dataSource, c -> {
                try (var update = c.prepareStatement("""
                        with own as (select id, expires_at <= clock_timestamp() as expired from task.runtime_process
                                      where id = ? and ended_at is null for update)
                        update task.runtime_process p set expires_at = clock_timestamp() + ? * interval '1 millisecond'
                          from own where p.id = own.id returning own.expired, clock_timestamp()""")) {
                    update.setObject(1, id);
                    update.setLong(2, lease.toMillis());
                    try (ResultSet row = update.executeQuery()) {
                        if (!row.next()) {
                            return Renewal.REFUSED;
                        }
                        if (row.getBoolean(1)) {
                            cameBack = row.getObject(2, OffsetDateTime.class);
                            return Renewal.LATE;
                        }
                        return Renewal.IN_TIME;
                    }
                }
            });
            if (answer == Renewal.LATE && settings.reconcilerEnabled) {
                returns++; // Only one thread renews. The reconciler stops what is lost.
            }
            if (answer != Renewal.REFUSED) {
                validUntil = begin + lease.toNanos();
            } else {
                replaced = true;
                renewal.shutdown();
                LOG.error("another process has replaced this one, so this one goes on with nothing. Stop it. To run several "
                        + "at the same time, set agentic.reconciler.multi-replica in all of them");
            }
        } catch (RuntimeException unavailable) {
            LOG.warnf("the lease of this process could not be renewed: %s", unavailable.getClass().getSimpleName());
        }
    }

    /**
     * Whether a step may ask an outside service now. If this process cannot record the answer, or if another one may have its
     * workflows, somebody else would have to ask again.
     */
    public boolean mayCall() {
        return canRecord.getAsBoolean() && !replaced
                && (!settings.multiReplica || validUntil - System.nanoTime() > 0 && stopped == returns);
    }

    @Override
    public int returns() {
        return returns;
    }

    @Override
    public void lostAreStopped(int returns) {
        stopped = returns;
    }

    /**
     * Ends the sessions of lost processes that still hold a lock. Otherwise nobody could go on with these workflows until the
     * database server notices that the other side is gone, which takes two hours by default, or as long as a process is stuck.
     */
    @Override
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void endLostSessions() {
        int ended = Transactions.inTransaction(dataSource, c -> {
            try (var end = c.prepareStatement("""
                    select count(pg_terminate_backend(a.pid)) from task.runtime_process p
                      join pg_stat_activity a on a.application_name = ?::text || p.id::text and a.datname = current_database()
                     where p.id <> ? and not""" + LEASED + """
                       and (a.xact_start is not null
                              or exists (select 1 from pg_locks l where l.pid = a.pid and l.locktype = 'advisory'))""")) {
                end.setString(1, RuntimeProcess.SESSION_PREFIX);
                end.setObject(2, id);
                setLeased(end, 3);
                try (ResultSet row = end.executeQuery()) {
                    row.next();
                    return row.getInt(1);
                }
            }
        });
        if (ended > 0) {
            LOG.warnf("ended %d database sessions of processes that are gone or stuck, because they still held locks", ended);
        }
    }

    @Override
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public Claim claim(String instanceId) {
        return claim(application, instanceId);
    }

    private Claim claim(Supplier<String> application, String instanceId) {
        return Transactions.inTransaction(dataSource, c -> {
            String engineId;
            try (var row = c.prepareStatement("select holder, engine_instance_id from task.instance where id = ?")) {
                row.setString(1, instanceId);
                try (ResultSet found = row.executeQuery()) {
                    if (!found.next()) {
                        return Claim.ELSEWHERE;
                    }
                    if (id.equals(found.getObject(1, UUID.class))) {
                        return Claim.HELD;
                    }
                    engineId = found.getString(2);
                }
            }
            if (!canRecord.getAsBoolean()) {
                return Claim.ELSEWHERE;
            }
            // Not while the other process stores something for it.
            if (engineId != null && !CheckpointLock.tryToTake(c, application.get(), engineId)) {
                return Claim.ELSEWHERE;
            }
            // The other process may be about to begin it if nobody holds it and it was changed recently.
            try (var take = c.prepareStatement("""
                    update task.instance i set holder = ?
                     where i.id = ?
                       and exists (select 1 from task.runtime_process own where own.id = ? and own.ended_at is null
                                      and own.expires_at > clock_timestamp())
                       and case when i.holder is null
                                then ? or i.updated_at < clock_timestamp() - ? * interval '1 millisecond'
                                else not exists (select 1 from task.runtime_process p where p.id = i.holder
                                                    and p.ended_at is null and """ + LEASED + """
                    )
                           end""")) {
                take.setObject(1, id);
                take.setString(2, instanceId);
                take.setObject(3, id);
                take.setBoolean(4, !settings.multiReplica);
                take.setLong(5, settings.startStaleAfter.toMillis());
                setLeased(take, 6);
                return take.executeUpdate() == 1 ? Claim.TAKEN : Claim.ELSEWHERE;
            }
        });
    }

    /**
     * For the start of the process, by the id of the engine. The registry does not know a workflow that another one runs as a step.
     *
     * <p>After {@link #restoreBeforeStart} the answer is no. Nobody holds the workflow then, and the reconciler restores it like
     * one of a lost process, while the application answers.
     */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public boolean mayRestore(String applicationId, String engineInstanceId) {
        if (restoring == null) restoring = System.nanoTime();
        boolean isLate = settings.reconcilerEnabled && System.nanoTime() - restoring >= restoreBeforeStart.toNanos();
        if (isLate && settings.multiReplica) return false;
        return registered(engineInstanceId).map(instance -> !isLate && claim(() -> applicationId, instance) != Claim.ELSEWHERE)
                .orElse(!settings.multiReplica);
    }

    /** Another replica may have the definition that this workflow needs. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void notRestored(String engineInstanceId) {
        if (settings.multiReplica) {
            registered(engineInstanceId).ifPresent(this::release);
        }
    }

    private void setLeased(PreparedStatement statement, int first) throws SQLException {
        statement.setObject(first, cameBack, Types.TIMESTAMP_WITH_TIMEZONE);
        statement.setLong(first + 1, lease.toMillis());
    }

    private Optional<String> registered(String engineInstanceId) {
        return Transactions.inTransaction(dataSource, c -> {
            try (var select = c.prepareStatement("select id from task.instance where engine_instance_id = ?")) {
                select.setString(1, engineInstanceId);
                try (ResultSet row = select.executeQuery()) {
                    return row.next() ? Optional.of(row.getString(1)) : Optional.<String>empty();
                }
            }
        });
    }

    @Override
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void release(String instanceId) {
        Transactions.inTransaction(dataSource, c -> {
            try (var release = c.prepareStatement("update task.instance set holder = null where id = ? and holder = ?")) {
                release.setString(1, instanceId);
                release.setObject(2, id);
                return release.executeUpdate();
            }
        });
    }

    @Override
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public Set<String> runElsewhere(Collection<String> instanceIds) {
        return select("""
                select i.id from task.instance i
                 where i.id = any (?)
                   and case when i.holder is null
                            then ? and i.updated_at >= clock_timestamp() - ? * interval '1 millisecond'
                            else i.holder <> ? and exists (select 1 from task.runtime_process p where p.id = i.holder
                                                              and p.ended_at is null and """ + LEASED + """
                )
                       end""", instanceIds, settings.multiReplica, settings.startStaleAfter.toMillis(), id, cameBack, lease.toMillis());
    }

    @Override
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public Set<String> lost(Collection<String> engineInstanceIds) {
        return select("select engine_instance_id from task.instance where engine_instance_id = any (?) and holder <> ?",
                engineInstanceIds, id);
    }

    /** The ids for which the statement has a row. */
    private Set<String> select(String sql, Collection<String> ids, Object... more) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        return Transactions.inTransaction(dataSource, c -> {
            Set<String> found = new HashSet<>();
            try (var select = c.prepareStatement(sql)) {
                select.setArray(1, c.createArrayOf("text", ids.toArray()));
                for (int i = 0; i < more.length; i++) {
                    if (more[i] == null) {
                        select.setNull(i + 2, Types.TIMESTAMP_WITH_TIMEZONE);
                    } else {
                        select.setObject(i + 2, more[i]);
                    }
                }
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        found.add(row.getString(1));
                    }
                }
            }
            return found;
        });
    }
}
