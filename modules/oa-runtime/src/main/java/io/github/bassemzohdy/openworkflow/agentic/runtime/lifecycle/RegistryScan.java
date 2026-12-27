package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.AgentTaskStatus;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/**
 * Read-only queries the reconciler and the observer need (WP-105c). They return ids and small values; every row that
 * is changed is then loaded and written through {@link InstanceStore#replace}, so the store's guards still apply.
 */
@Singleton
public class RegistryScan {

    /** A registry row, located by id, with its tenant (the tenant is needed to load it). */
    public record Ref(String id, String tenant) {
    }

    /** What a pass compares with the engine. {@code engineInstanceId} is null if the engine has not got the workflow yet. */
    record OpenRow(Ref ref, InstanceStatus status, String engineInstanceId, String definitionId, String definitionVersion) {
    }

    /** A stable position in a deadline-ordered scan. */
    record DeadlineRef(String id, String tenant, Instant deadline) {
        Ref ref() { return new Ref(id, tenant); }
    }

    record StaleRef(String id, String tenant, Instant updatedAt) {
        Ref ref() { return new Ref(id, tenant); }
    }

    /** An agent run that is recorded as running, with the liveness fields the reconciler reads. */
    public record AgentRun(String taskId, String instanceId, AgentTaskStatus status, String bridge, Instant leaseUntil) {
    }

    private final DataSource dataSource;

    @Inject
    public RegistryScan(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    /** Rows in the given statuses with an id after the cursor, in id order. Pass an empty cursor to start. */
    List<OpenRow> page(Set<InstanceStatus> statuses, String afterId, int limit) {
        String sql = "select id, tenant, status, engine_instance_id, definition_id, definition_version from task.instance"
                + " where status in (" + marks(statuses.size())
                + ") and id > ? order by id limit ?";
        return query(sql, statement -> {
            int next = bindNames(statement, statuses, 1);
            statement.setString(next, afterId);
            statement.setInt(next + 1, limit);
        }, rs -> new OpenRow(new Ref(rs.getString("id"), rs.getString("tenant")), InstanceStatus.valueOf(rs.getString("status")),
                rs.getString("engine_instance_id"), rs.getString("definition_id"), rs.getString("definition_version")));
    }

    /** Rows in the given statuses that have not changed since {@code updatedBefore}, oldest first. */
    public List<Ref> staleInStatus(Set<InstanceStatus> statuses, Instant updatedBefore, int limit) {
        String sql = "select id, tenant from task.instance where status in (" + marks(statuses.size())
                + ") and updated_at < ? order by updated_at limit ?";
        return query(sql, statement -> {
            int next = bindNames(statement, statuses, 1);
            statement.setTimestamp(next, Timestamp.from(updatedBefore));
            statement.setInt(next + 1, limit);
        }, rs -> new Ref(rs.getString("id"), rs.getString("tenant")));
    }

    List<StaleRef> stalePage(InstanceStatus status, Instant before, int limit, StaleRef after, StaleRef through) {
        String lower = after == null ? "" : " and (updated_at, id) > (?, ?)";
        String upper = through == null ? "" : " and (updated_at, id) <= (?, ?)";
        return query("select id, tenant, updated_at from task.instance where status = ? and updated_at < ?"
                + lower + upper + " order by updated_at, id limit ?", statement -> {
            int i = 1; statement.setString(i++, status.name()); statement.setTimestamp(i++, Timestamp.from(before));
            if (after != null) { statement.setTimestamp(i++, Timestamp.from(after.updatedAt())); statement.setString(i++, after.id()); }
            if (through != null) { statement.setTimestamp(i++, Timestamp.from(through.updatedAt())); statement.setString(i++, through.id()); }
            statement.setInt(i, limit);
        }, rs -> new StaleRef(rs.getString("id"), rs.getString("tenant"), rs.getTimestamp("updated_at").toInstant()));
    }

    /** When the last {@code wait} step ends that the workflow is in now. */
    public Optional<Instant> pauseEnd(String engineInstanceId) {
        return query("select max(ends_at) as ends_at from task.pause where workflow_id = ? having max(ends_at) is not null",
                statement -> statement.setString(1, engineInstanceId), rs -> rs.getTimestamp("ends_at").toInstant())
                .stream().findFirst();
    }

    /** Waiting rows whose wait deadline has been reached at {@code now} (ADR 0019, Deadlines). */
    public List<Ref> waitsPastDeadline(Instant now, int limit) {
        return query("""
                select id, tenant from task.instance
                 where status = 'WAITING' and wait_deadline is not null and wait_deadline <= ?
                 order by wait_deadline limit ?
                """, statement -> {
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setInt(2, limit);
        }, rs -> new Ref(rs.getString("id"), rs.getString("tenant")));
    }

    List<DeadlineRef> waitDeadlinePage(Instant now, int limit, DeadlineRef after, DeadlineRef through) {
        String lower = after == null ? "" : " and (wait_deadline, id) > (?, ?)";
        String upper = through == null ? "" : " and (wait_deadline, id) <= (?, ?)";
        return query("""
                select id, tenant, wait_deadline from task.instance
                 where status = 'WAITING' and wait_deadline is not null and wait_deadline <= ?
                """ + lower + upper + " order by wait_deadline, id limit ?", statement -> {
            int i = 1; statement.setTimestamp(i++, Timestamp.from(now));
            if (after != null) { statement.setTimestamp(i++, Timestamp.from(after.deadline())); statement.setString(i++, after.id()); }
            if (through != null) { statement.setTimestamp(i++, Timestamp.from(through.deadline())); statement.setString(i++, through.id()); }
            statement.setInt(i, limit);
        }, rs -> new DeadlineRef(rs.getString("id"), rs.getString("tenant"), rs.getTimestamp("wait_deadline").toInstant()));
    }

    /** Expired original pins or an expired stricter current setting, earliest effective deadline first. */
    public List<Ref> livePastLifetime(Instant now, Optional<Instant> currentCutoff, int limit) {
        return livePastLifetime(now, currentCutoff, limit, false);
    }

    public List<Ref> livePastLifetime(Instant now, Optional<Instant> currentCutoff, int limit, boolean includeStarting) {
        return livePastLifetime(now, currentCutoff, limit, includeStarting, 0);
    }

    List<Ref> livePastLifetime(Instant now, Optional<Instant> currentCutoff, int limit, boolean includeStarting, int offset) {
        Objects.requireNonNull(now); Objects.requireNonNull(currentCutoff);
        if (currentCutoff.isEmpty()) {
            // The default deployment has no current setting; use the pin index instead of scanning every instance.
            return query("""
                    select i.id, i.tenant from task.instance_lifetime p
                      join task.instance i on i.id = p.instance_id
                     where p.deadline <= ? and i.status in ('STARTING', 'RUNNING', 'WAITING')
                       and (? or i.status <> 'STARTING')
                     order by p.deadline, i.id limit ? offset ?
                    """, statement -> {
                statement.setTimestamp(1, Timestamp.from(now)); statement.setBoolean(2, includeStarting); statement.setInt(3, limit);
                statement.setInt(4, offset);
            }, rs -> new Ref(rs.getString("id"), rs.getString("tenant")));
        }
        Timestamp cutoff = Timestamp.from(currentCutoff.orElseThrow());
        return query("""
                select i.id, i.tenant from task.instance i
                  left join task.instance_lifetime p on p.instance_id = i.id
                 where i.status in ('STARTING', 'RUNNING', 'WAITING')
                   and (? or i.status <> 'STARTING')
                   and (p.deadline <= ? or (cast(? as timestamptz) is not null and i.created_at <= ?))
                 order by least(p.deadline, i.created_at + (cast(? as timestamptz) - cast(? as timestamptz))), i.id
                 limit ? offset ?
                """, statement -> {
            statement.setBoolean(1, includeStarting); statement.setTimestamp(2, Timestamp.from(now)); statement.setTimestamp(3, cutoff);
            statement.setTimestamp(4, cutoff); statement.setTimestamp(5, Timestamp.from(now));
            statement.setTimestamp(6, cutoff); statement.setInt(7, limit); statement.setInt(8, offset);
        }, rs -> new Ref(rs.getString("id"), rs.getString("tenant")));
    }

    /** Keyset page: changes to earlier rows cannot shift the position of later rows. */
    List<DeadlineRef> lifetimePage(Instant now, Optional<Instant> currentCutoff, int limit,
                                   boolean includeStarting, DeadlineRef after, DeadlineRef through) {
        String cursor = after == null ? "" : " and (deadline, id) > (?, ?)";
        String upper = through == null ? "" : " and (deadline, id) <= (?, ?)";
        if (currentCutoff.isEmpty()) {
            return query("""
                    select i.id, i.tenant, p.deadline from task.instance_lifetime p
                      join task.instance i on i.id = p.instance_id
                     where p.deadline <= ? and i.status in ('STARTING', 'RUNNING', 'WAITING')
                       and (? or i.status <> 'STARTING')
                    """ + (after == null ? "" : " and (p.deadline, i.id) > (?, ?)")
                    + (through == null ? "" : " and (p.deadline, i.id) <= (?, ?)")
                    + " order by p.deadline, i.id limit ?", statement -> {
                int i = 1; statement.setTimestamp(i++, Timestamp.from(now)); statement.setBoolean(i++, includeStarting);
                if (after != null) { statement.setTimestamp(i++, Timestamp.from(after.deadline())); statement.setString(i++, after.id()); }
                if (through != null) { statement.setTimestamp(i++, Timestamp.from(through.deadline())); statement.setString(i++, through.id()); }
                statement.setInt(i, limit);
            }, rs -> new DeadlineRef(rs.getString("id"), rs.getString("tenant"), rs.getTimestamp("deadline").toInstant()));
        }
        Timestamp cutoff = Timestamp.from(currentCutoff.orElseThrow());
        return query("""
                select id, tenant, deadline from (
                  select i.id, i.tenant, least(p.deadline, i.created_at +
                         (cast(? as timestamptz) - cast(? as timestamptz))) as deadline
                    from task.instance i left join task.instance_lifetime p on p.instance_id = i.id
                   where i.status in ('STARTING', 'RUNNING', 'WAITING') and (? or i.status <> 'STARTING')
                     and (p.deadline <= ? or i.created_at <= ?)
                ) eligible where true
                """ + cursor + upper + " order by deadline, id limit ?", statement -> {
            int i = 1; statement.setTimestamp(i++, Timestamp.from(now)); statement.setTimestamp(i++, cutoff);
            statement.setBoolean(i++, includeStarting); statement.setTimestamp(i++, Timestamp.from(now));
            statement.setTimestamp(i++, cutoff);
            if (after != null) { statement.setTimestamp(i++, Timestamp.from(after.deadline())); statement.setString(i++, after.id()); }
            if (through != null) { statement.setTimestamp(i++, Timestamp.from(through.deadline())); statement.setString(i++, through.id()); }
            statement.setInt(i, limit);
        }, rs -> new DeadlineRef(rs.getString("id"), rs.getString("tenant"), rs.getTimestamp("deadline").toInstant()));
    }

    /** The immutable original deadline, absent for unbounded or pre-migration starts. */
    public Optional<Instant> pinnedLifetime(String instanceId) {
        return query("select deadline from task.instance_lifetime where instance_id = ?",
                statement -> statement.setString(1, instanceId), rs -> rs.getTimestamp(1).toInstant()).stream().findFirst();
    }

    /** How the engine ended this workflow. Empty if it has not ended it, or if the registry was told in the usual way. */
    public Optional<EngineEnd> engineEnd(String instanceId) {
        return query("select engine_end from task.instance where id = ? and engine_end is not null",
                statement -> statement.setString(1, instanceId), rs -> EngineEnd.valueOf(rs.getString(1))).stream().findFirst();
    }

    /** Whether the engine's id of this workflow was recorded and the engine has not begun it: none of its steps has run. */
    public boolean isPrepared(String instanceId) {
        return !query("select 1 from task.instance where id = ? and engine_start = 'PREPARED'",
                statement -> statement.setString(1, instanceId), rs -> true).isEmpty();
    }

    /** The registry row that holds this engine instance, if any. */
    public Optional<Ref> byEngineInstanceId(String engineInstanceId) {
        List<Ref> rows = query("select id, tenant from task.instance where engine_instance_id = ?", statement ->
                statement.setString(1, engineInstanceId), rs -> new Ref(rs.getString("id"), rs.getString("tenant")));
        return rows.stream().findFirst();
    }

    /** As above for many of them, by the id of the engine. Those without a row are missing. */
    Map<String, Ref> byEngineInstanceIds(Collection<String> engineInstanceIds) {
        return query("select engine_instance_id, id, tenant from task.instance where engine_instance_id = any (?)", statement ->
                        statement.setArray(1, statement.getConnection().createArrayOf("text", engineInstanceIds.toArray())),
                rs -> Map.entry(rs.getString(1), new Ref(rs.getString(2), rs.getString(3)))).stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** The resume epoch of a registry row, by registry id (ADR 0019; WP-105c). Empty when no row has this id. */
    public OptionalLong resumeEpoch(String instanceId) {
        List<Long> epochs = query("select resume_epoch from task.instance where id = ?", statement ->
                statement.setString(1, instanceId), rs -> rs.getLong("resume_epoch"));
        return epochs.isEmpty() ? OptionalLong.empty() : OptionalLong.of(epochs.get(0));
    }

    /**
     * The resume epoch of the row that holds this engine instance. A task sees the engine's id (Flow's
     * {@code X-Flow-Instance-Id}), so this is the lookup a task uses. Empty when no row holds the engine id.
     */
    public OptionalLong resumeEpochOfEngineInstance(String engineInstanceId) {
        List<Long> epochs = query("select resume_epoch from task.instance where engine_instance_id = ?", statement ->
                statement.setString(1, engineInstanceId), rs -> rs.getLong("resume_epoch"));
        return epochs.isEmpty() ? OptionalLong.empty() : OptionalLong.of(epochs.get(0));
    }

    /**
     * Agent runs recorded in RUNNING or RESUMING whose lease is missing or ended before {@code now}. A run without a
     * live lease belongs to a process that is gone, or to none (ADR 0023, decision 7; see {@link AgentRunPolicy}).
     */
    public List<AgentRun> agentRunsWithoutLiveLease(Instant now, String after, int limit) {
        return query("""
                select id, instance_id, status, bridge, lease_until from task.agent_task
                 where status in ('RUNNING', 'RESUMING') and (lease_until is null or lease_until < ?)
                   and id > ?
                 order by id limit ?
                """, statement -> {
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setString(2, after);
            statement.setInt(3, limit);
        }, rs -> new AgentRun(rs.getString("id"), rs.getString("instance_id"),
                AgentTaskStatus.valueOf(rs.getString("status")), rs.getString("bridge"),
                rs.getTimestamp("lease_until") == null ? null : rs.getTimestamp("lease_until").toInstant()));
    }

    private static String marks(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }

    private static int bindNames(PreparedStatement statement, Set<InstanceStatus> statuses, int from)
            throws SQLException {
        int index = from;
        for (InstanceStatus status : statuses.stream().sorted().collect(Collectors.toList())) {
            statement.setString(index++, status.name());
        }
        return index;
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    @FunctionalInterface
    private interface RowMapper<T> {
        T map(ResultSet rs) throws SQLException;
    }

    private <T> List<T> query(String sql, Binder binder, RowMapper<T> mapper) {
        return Transactions.inTransaction(dataSource, (Connection connection) -> {
            List<T> out = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                binder.bind(statement);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        out.add(mapper.map(rs));
                    }
                }
            }
            return out;
        });
    }
}
