package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CheckpointLock;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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

    private final DataSource dataSource;
    private final LifecycleSettings settings;
    private final Duration lease;
    private final Supplier<String> application;
    private final UUID id = UUID.randomUUID();
    private final ScheduledExecutorService renewal = Executors.newSingleThreadScheduledExecutor(work -> {
        Thread thread = new Thread(work, "agentic-lease");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean replaced;

    @Inject
    public WorkflowHolders(DataSource dataSource, LifecycleSettings settings,
                           @ConfigProperty(name = "agentic.replicas.lease", defaultValue = "PT30S") Duration lease,
                           Instance<WorkflowApplication> application) {
        this(dataSource, settings, lease, () -> application.get().id());
    }

    /** @param application the engine's name of the application, which is the same in all replicas */
    public WorkflowHolders(DataSource dataSource, LifecycleSettings settings, Duration lease, Supplier<String> application) {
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
        renewal.scheduleWithFixedDelay(this::renew, pause, pause, TimeUnit.MILLISECONDS);
    }

    /** Records this process, before the engine restores or begins anything. */
    public void begin() {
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

    /** A lease that has expired can be renewed: what another process took in the meantime is lost, and only that. */
    public void renew() {
        try {
            int renewed = Transactions.inTransaction(dataSource, c -> {
                try (var update = c.prepareStatement("""
                        update task.runtime_process set expires_at = clock_timestamp() + ? * interval '1 millisecond'
                         where id = ? and ended_at is null""")) {
                    update.setLong(1, lease.toMillis());
                    update.setObject(2, id);
                    return update.executeUpdate();
                }
            });
            if (renewed == 0) {
                replaced = true;
                renewal.shutdown();
                LOG.error("another process has replaced this one, so this one goes on with nothing. Stop it. To run several "
                        + "at the same time, set agentic.reconciler.multi-replica in all of them");
            }
        } catch (RuntimeException unavailable) {
            LOG.warnf("the lease of this process could not be renewed: %s", unavailable.getClass().getSimpleName());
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
                                                    and p.ended_at is null and p.expires_at > clock_timestamp())
                           end""")) {
                take.setObject(1, id);
                take.setString(2, instanceId);
                take.setObject(3, id);
                take.setBoolean(4, !settings.multiReplica);
                take.setLong(5, settings.startStaleAfter.toMillis());
                return take.executeUpdate() == 1 ? Claim.TAKEN : Claim.ELSEWHERE;
            }
        });
    }

    /** For the start of the process, by the id of the engine. The registry does not know a workflow that another one runs as a step. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public boolean mayRestore(String applicationId, String engineInstanceId) {
        return registered(engineInstanceId).map(instance -> claim(() -> applicationId, instance) != Claim.ELSEWHERE)
                .orElse(!settings.multiReplica);
    }

    /** Another replica may have the definition that this workflow needs. */
    @Transactional(Transactional.TxType.NOT_SUPPORTED)
    public void notRestored(String engineInstanceId) {
        if (settings.multiReplica) {
            registered(engineInstanceId).ifPresent(this::release);
        }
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
                                                              and p.ended_at is null and p.expires_at > clock_timestamp())
                       end""", instanceIds, settings.multiReplica, settings.startStaleAfter.toMillis(), id);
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
                    select.setObject(i + 2, more[i]);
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
