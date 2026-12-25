package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.RiskTier;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.HumanDecisionAudit;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.HumanTaskAudit;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * SQL of the {@code human} schema (V77_12 and later) on a connection whose transaction the caller owns. The database repeats
 * the rules: an unrecorded, unordered or incomplete change does not commit. Nothing here authorizes anyone.
 */
final class HumanTaskStore {

    /** A decision as retained, for the people who may read its task. */
    record RetainedDecision(HumanDecision decision, Instant decidedAt) {
    }

    record TaskKey(String tenant, Ulid task) {
    }

    /** Who gets a task that is escalated, and how much of its path is used up then. */
    record Escalation(Subject person, int level) {
    }

    private static final Logger LOG = Logger.getLogger(HumanTaskStore.class);
    private static final String UNIQUE_VIOLATION = "23505";
    private static final String CHECK_VIOLATION = "23514";

    private static final String TASK_COLUMNS = """
            t.tenant, t.task_id, t.instance_id, t.wait_key, t.occurrence, t.version, t.status, t.title, t.instructions,
            t.initiator_kind, t.initiator_id, t.agent_kind, t.agent_id, t.assignee_id, t.risk_tier, t.separation,
            t.policy_id, t.policy_version, t.escalation_path, t.escalation_level, t.escalate_after_ms, t.created_at,
            t.due_at, coalesce((select h.occurred_at from human.transition h where h.tenant = t.tenant
                                   and h.task_id = t.task_id and h.version = t.version), t.created_at) as changed_at
            """;

    private static final String TRANSITION_COLUMNS = """
            tenant, task_id, version, kind, from_status, to_status, from_assignee, to_assignee, escalation_level,
            actor_kind, actor_id, reason, request_id, request_fingerprint, policy_id, policy_version, audit_event_id,
            occurred_at
            """;

    /** Runs reads in one short transaction. */
    static <T> T read(DataSource dataSource, Transactions.Work<T> work) {
        try {
            return bounded(dataSource, work);
        } catch (StoreUnavailableException failure) {
            throw new HumanTaskException(Reason.UNAVAILABLE, "human tasks cannot be read now", loggable(failure));
        }
    }

    /**
     * Runs one change in one short transaction. What a constraint refuses, at commit too, certainly did not happen and is
     * a conflict. Any other failure leaves the outcome open, because a commit can succeed although its reply is lost.
     */
    static <T> T write(DataSource dataSource, Transactions.Work<T> work) {
        try {
            return bounded(dataSource, work);
        } catch (StoreUnavailableException failure) {
            SQLException cause = loggable(failure);
            if (UNIQUE_VIOLATION.equals(cause.getSQLState()) || CHECK_VIOLATION.equals(cause.getSQLState())) {
                LOG.warnf("the database refused a human task change: %s", cause.getMessage());
                throw new HumanTaskException(Reason.CONFLICT,
                        "the task, its workflow wait or the request id no longer allows this; nothing was changed", cause);
            }
            throw new HumanTaskException(Reason.UNAVAILABLE,
                    "the change is not confirmed; repeat the same request to learn the outcome", cause);
        }
    }

    /**
     * The database error as it may be logged. Its first line names the broken rule. The lines after it can quote the
     * refused row, with the task's text or a decision in it, so they are dropped.
     */
    private static SQLException loggable(StoreUnavailableException failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        SQLException safe = new SQLException(String.valueOf(cause.getMessage()).lines().findFirst().orElse(""),
                cause instanceof SQLException error ? error.getSQLState() : null);
        safe.setStackTrace(cause.getStackTrace());
        return safe;
    }

    private static <T> T bounded(DataSource dataSource, Transactions.Work<T> work) {
        return Transactions.inBoundedPostgresTransaction(dataSource, work, 2_000, 5_000, 5_000);
    }

    Optional<RetainedHumanTask> find(Connection connection, String tenant, Ulid task) throws SQLException {
        return one(connection, " where t.tenant = ? and t.task_id = ?", tenant, task.value());
    }

    /** As {@link #find}, holding the row until the transaction ends. The wait must be locked first. */
    Optional<RetainedHumanTask> lock(Connection connection, String tenant, Ulid task) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement(
                "select 1 from human.task where tenant = ? and task_id = ? for update")) {
            lock.setString(1, tenant);
            lock.setString(2, task.value());
            lock.executeQuery().close();
        }
        // This statement would not see the history of a version that was committed while it waited for the lock.
        return find(connection, tenant, task);
    }

    /** The task that a listen occurrence already has, whatever its state. */
    Optional<RetainedHumanTask> byOccurrence(Connection connection, String tenant, Ulid instance, String occurrence)
            throws SQLException {
        return one(connection, " where t.tenant = ? and t.instance_id = ? and t.occurrence = ?", tenant,
                instance.value(), occurrence);
    }

    private static Optional<RetainedHumanTask> one(Connection connection, String where, String... keys)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "select " + TASK_COLUMNS + " from human.task t" + where)) {
            for (int i = 0; i < keys.length; i++) {
                select.setString(i + 1, keys[i]);
            }
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? Optional.of(task(row)) : Optional.empty();
            }
        }
    }

    /** Tasks of a tenant in id order after {@code after}, optionally only one person's or one status. */
    List<RetainedHumanTask> list(Connection connection, String tenant, String assignee, HumanTaskStatus status,
                                 Ulid after, int limit) throws SQLException {
        StringBuilder sql = new StringBuilder("select ").append(TASK_COLUMNS).append(" from human.task t where t.tenant = ?");
        List<String> values = new ArrayList<>(List.of(tenant));
        if (assignee != null) {
            sql.append(" and t.assignee_id = ?");
            values.add(assignee);
        }
        if (status != null) {
            sql.append(" and t.status = ?");
            values.add(status.name());
        }
        if (after != null) {
            sql.append(" and t.task_id > ?");
            values.add(after.value());
        }
        sql.append(" order by t.task_id limit ?");
        try (PreparedStatement select = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < values.size(); i++) {
                select.setString(i + 1, values.get(i));
            }
            select.setInt(values.size() + 1, limit);
            try (ResultSet rows = select.executeQuery()) {
                List<RetainedHumanTask> tasks = new ArrayList<>();
                while (rows.next()) {
                    tasks.add(task(rows));
                }
                return List.copyOf(tasks);
            }
        }
    }

    /** The task's history after a version, oldest first. */
    List<HumanTaskTransition> history(Connection connection, String tenant, Ulid task, long after, int limit)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("select " + TRANSITION_COLUMNS
                + " from human.transition where tenant = ? and task_id = ? and version > ? order by version limit ?")) {
            select.setString(1, tenant);
            select.setString(2, task.value());
            select.setLong(3, after);
            select.setInt(4, limit);
            try (ResultSet rows = select.executeQuery()) {
                List<HumanTaskTransition> history = new ArrayList<>();
                while (rows.next()) {
                    history.add(transition(rows));
                }
                return List.copyOf(history);
            }
        }
    }

    /** The change a caller's request id already made in this tenant. */
    Optional<HumanTaskTransition> byRequest(Connection connection, String tenant, Ulid request) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("select " + TRANSITION_COLUMNS
                + " from human.transition where tenant = ? and request_id = ?")) {
            select.setString(1, tenant);
            select.setString(2, request.value());
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? Optional.of(transition(row)) : Optional.empty();
            }
        }
    }

    /**
     * What this id is when it works in the task's instance without being a person: the initiator, the agent of the grant
     * that the instance started under or runs under now, or an agent that received part of such a grant. Empty for
     * everyone else. A person is not refused here because some other instance names them.
     */
    Optional<SubjectKind> workerKind(Connection connection, RetainedHumanTask task, String id) throws SQLException {
        if (task.initiator().kind() != SubjectKind.USER && task.initiator().id().equals(id)) {
            return Optional.of(task.initiator().kind());
        }
        if (task.agent() != null && task.agent().id().equals(id)) {
            return Optional.of(task.agent().kind());
        }
        try (PreparedStatement select = connection.prepareStatement("""
                with recursive working as (
                    select g.id, g.agent_kind, g.agent_id
                      from identity.instance_authority a
                      join identity.delegation_grant g on g.tenant = a.tenant and g.id in (a.grant_id, a.initial_grant_id)
                     where a.tenant = ? and a.instance_id = ?
                    union
                    select c.id, c.agent_kind, c.agent_id
                      from identity.delegation_grant c join working w on c.parent_grant_id = w.id)
                select agent_kind from working where agent_id = ? limit 1
                """)) {
            select.setString(1, task.tenant());
            select.setString(2, task.instanceId().value());
            select.setString(3, id);
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? Optional.of(SubjectKind.valueOf(row.getString(1))) : Optional.empty();
            }
        }
    }

    /** Whether this person may hold the task: not an initiator who must stay away from it, and nobody who did its work. */
    boolean mayHold(Connection connection, RetainedHumanTask task, Subject person) throws SQLException {
        return !task.separatedFrom(person) && workerKind(connection, task, person.id()).isEmpty();
    }

    /** The next person on the approved path who may hold the task, if any is left. Entries that may not are used up. */
    Optional<Escalation> escalation(Connection connection, RetainedHumanTask task) throws SQLException {
        List<String> path = task.escalationPath();
        for (int level = task.escalationLevel(); level < path.size(); level++) {
            Subject next = person(path.get(level));
            if (!next.equals(task.assignee()) && mayHold(connection, task, next)) {
                return Optional.of(new Escalation(next, level + 1));
            }
        }
        return Optional.empty();
    }

    /** Who started the instance and which agent acts for them, from the platform's own records. */
    record Origin(Subject initiator, Subject agent) {
    }

    /** Reads the origin and holds the instance row until the transaction ends. */
    Optional<Origin> lockOrigin(Connection connection, String tenant, Ulid instance) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select i.owner_kind, i.owner_id, g.agent_kind, g.agent_id
                  from task.instance i
                  left join identity.instance_authority a on a.tenant = i.tenant and a.instance_id = i.id
                  left join identity.delegation_grant g on g.tenant = a.tenant and g.id = a.grant_id
                 where i.tenant = ? and i.id = ? for update of i
                """)) {
            select.setString(1, tenant);
            select.setString(2, instance.value());
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? Optional.of(new Origin(subject(row.getString(1), row.getString(2)),
                        subject(row.getString(3), row.getString(4)))) : Optional.empty();
            }
        }
    }

    void insert(Connection connection, RetainedHumanTask task) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                insert into human.task (tenant, task_id, instance_id, wait_key, occurrence, version, status, title,
                    instructions, initiator_kind, initiator_id, agent_kind, agent_id, assignee_id, risk_tier, separation,
                    policy_id, policy_version, escalation_path, escalation_level, escalate_after_ms, created_at, due_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            insert.setString(1, task.tenant());
            insert.setString(2, task.id().value());
            insert.setString(3, task.instanceId().value());
            insert.setString(4, task.waitKey());
            insert.setString(5, task.occurrence());
            insert.setLong(6, task.version());
            insert.setString(7, task.status().name());
            insert.setString(8, task.title());
            insert.setString(9, task.instructions());
            insert.setString(10, task.initiator().kind().name());
            insert.setString(11, task.initiator().id());
            insert.setString(12, task.agent() == null ? null : task.agent().kind().name());
            insert.setString(13, id(task.agent()));
            insert.setString(14, id(task.assignee()));
            insert.setString(15, task.riskTier().name());
            insert.setString(16, task.separation().name());
            insert.setString(17, task.riskPolicy().policyId());
            insert.setString(18, task.riskPolicy().policySetVersion());
            insert.setArray(19, connection.createArrayOf("text", task.escalationPath().toArray()));
            insert.setInt(20, task.escalationLevel());
            insert.setObject(21, task.escalateAfter() == null ? null : task.escalateAfter().toMillis(), Types.BIGINT);
            insert.setTimestamp(22, Timestamp.from(task.createdAt()));
            insert.setTimestamp(23, Timestamp.from(task.dueAt()));
            insert.executeUpdate();
        }
    }

    /** Moves a locked task to its next version. False when it is no longer at the version it was locked at. */
    boolean advance(Connection connection, RetainedHumanTask task, HumanTaskTransition next) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("""
                update human.task set version = version + 1, status = ?, assignee_id = ?, escalation_level = ?
                 where tenant = ? and task_id = ? and version = ?
                """)) {
            update.setString(1, next.to().name());
            update.setString(2, id(next.toAssignee()));
            update.setInt(3, next.escalationLevel());
            update.setString(4, task.tenant());
            update.setString(5, task.id().value());
            update.setLong(6, task.version());
            return update.executeUpdate() == 1;
        }
    }

    /** Writes the audit event and then the history row that names it. */
    void record(Connection connection, HumanTaskTransition next, Ulid instance) throws SQLException {
        HumanTaskAudit.append(connection, audit(next, instance));
        insert(connection, next);
    }

    /** Writes a decision with its audit event, its history row and its blocked wake-up. */
    void record(Connection connection, HumanTaskTransition next, HumanDecision decision, RetainedHumanTask task)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                insert into human.decision (tenant, decision_id, task_id, expected_version, actor_id, outcome, content,
                    fingerprint, instance_id, wait_key)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            insert.setString(1, decision.tenant());
            insert.setString(2, decision.id().value());
            insert.setString(3, decision.taskId().value());
            insert.setLong(4, decision.expectedVersion());
            insert.setString(5, decision.actor().id());
            insert.setString(6, decision.outcome().name());
            insert.setString(7, decision.content());
            insert.setString(8, decision.fingerprint());
            insert.setString(9, task.instanceId().value());
            insert.setString(10, task.waitKey());
            insert.executeUpdate();
        }
        HumanDecisionAudit.append(connection, decision, task.instanceId(), next.occurredAt());
        insert(connection, next);
        try (PreparedStatement insert = connection.prepareStatement("""
                insert into human.pending (tenant, decision_id, audit_event_id, audit_occurred_at, audit_state, wake_state)
                values (?, ?, ?, ?, 'RECORDED', 'BLOCKED')
                """)) {
            insert.setString(1, decision.tenant());
            insert.setString(2, decision.id().value());
            insert.setString(3, next.auditEventId().value());
            insert.setTimestamp(4, Timestamp.from(next.occurredAt()));
            insert.executeUpdate();
        }
    }

    private static void insert(Connection connection, HumanTaskTransition next) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("insert into human.transition (" + TRANSITION_COLUMNS
                + ") values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, next.tenant());
            insert.setString(2, next.taskId().value());
            insert.setLong(3, next.version());
            insert.setString(4, next.kind().name());
            insert.setString(5, next.from() == null ? null : next.from().name());
            insert.setString(6, next.to().name());
            insert.setString(7, id(next.fromAssignee()));
            insert.setString(8, id(next.toAssignee()));
            insert.setInt(9, next.escalationLevel());
            insert.setString(10, next.actor().kind().name());
            insert.setString(11, next.actor().id());
            insert.setString(12, next.reason());
            insert.setString(13, next.requestId() == null ? null : next.requestId().value());
            insert.setString(14, next.requestFingerprint());
            insert.setString(15, next.policy() == null ? null : next.policy().policyId());
            insert.setString(16, next.policy() == null ? null : next.policy().policySetVersion());
            insert.setString(17, next.auditEventId().value());
            insert.setTimestamp(18, Timestamp.from(next.occurredAt()));
            insert.executeUpdate();
        }
    }

    /**
     * Whether the retained rows still say that this exact decision was recorded: the decision, the completed task, the
     * history row, the wake-up and the sealed audit event all agree. Changed or missing data is never taken for a success.
     */
    boolean intact(Connection connection, HumanTaskTransition retained, HumanDecision decision) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select t.instance_id
                  from human.decision d
                  join human.task t on t.tenant = d.tenant and t.task_id = d.task_id and t.instance_id = d.instance_id
                                   and t.wait_key = d.wait_key and t.assignee_id = d.actor_id
                  join human.pending p on p.tenant = d.tenant and p.decision_id = d.decision_id
                 where d.tenant = ? and d.decision_id = ? and d.task_id = ? and d.expected_version = ? and d.actor_id = ?
                   and d.outcome = ? and d.content is not distinct from ?::text and d.fingerprint = ?
                   and t.status = 'COMPLETED' and t.version = d.expected_version + 1
                   and p.audit_event_id = d.decision_id and p.audit_occurred_at = ? and p.audit_state = 'RECORDED'
                """)) {
            select.setString(1, decision.tenant());
            select.setString(2, decision.id().value());
            select.setString(3, decision.taskId().value());
            select.setLong(4, decision.expectedVersion());
            select.setString(5, decision.actor().id());
            select.setString(6, decision.outcome().name());
            select.setString(7, decision.content());
            select.setString(8, decision.fingerprint());
            select.setTimestamp(9, Timestamp.from(retained.occurredAt()));
            try (ResultSet row = select.executeQuery()) {
                return row.next() && HumanDecisionAudit.matches(connection, decision, Ulid.parse(row.getString(1)),
                        retained.occurredAt());
            }
        }
    }

    /** As above for a change that is not a decision: the history row and its sealed audit event agree. */
    boolean intact(Connection connection, HumanTaskTransition retained) throws SQLException {
        Optional<RetainedHumanTask> task = find(connection, retained.tenant(), retained.taskId());
        return task.isPresent() && task.get().version() >= retained.version()
                && HumanTaskAudit.matches(connection, audit(retained, task.get().instanceId()));
    }

    Optional<RetainedDecision> decision(Connection connection, RetainedHumanTask task) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select d.decision_id, d.expected_version, d.actor_id, d.outcome, d.content, p.audit_occurred_at
                  from human.decision d join human.pending p on p.tenant = d.tenant and p.decision_id = d.decision_id
                 where d.tenant = ? and d.task_id = ?
                """)) {
            select.setString(1, task.tenant());
            select.setString(2, task.id().value());
            try (ResultSet row = select.executeQuery()) {
                return row.next() ? Optional.of(new RetainedDecision(new HumanDecision(Ulid.parse(row.getString(1)),
                        task.tenant(), task.id(), row.getLong(2), new Subject(SubjectKind.USER, row.getString(3)),
                        HumanDecision.Outcome.valueOf(row.getString(4)), row.getString(5)),
                        row.getTimestamp(6).toInstant())) : Optional.empty();
            }
        }
    }

    /** The decisions recorded for these tasks. A task without one is not in the result. */
    Map<TaskKey, Ulid> decisions(Connection connection, Collection<TaskKey> tasks) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select d.tenant, d.task_id, d.decision_id
                  from unnest(?::text[], ?::text[]) as wanted(tenant, task_id)
                  join human.decision d on d.tenant = wanted.tenant and d.task_id = wanted.task_id
                """)) {
            select.setArray(1, connection.createArrayOf("text", tasks.stream().map(TaskKey::tenant).toArray()));
            select.setArray(2, connection.createArrayOf("text", tasks.stream().map(key -> key.task().value()).toArray()));
            try (ResultSet rows = select.executeQuery()) {
                Map<TaskKey, Ulid> decisions = new HashMap<>();
                while (rows.next()) {
                    decisions.put(new TaskKey(rows.getString(1), Ulid.parse(rows.getString(2))),
                            Ulid.parse(rows.getString(3)));
                }
                return decisions;
            }
        }
    }

    /** Active tasks whose due time passed or that nothing waits for any more, in key order after {@code after}. */
    List<TaskKey> ended(Connection connection, TaskKey after, int limit) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select t.tenant, t.task_id
                  from human.task t
                  join task.instance i on i.tenant = t.tenant and i.id = t.instance_id
                  join inbox.delivery l on l.tenant = t.tenant and l.instance_id = t.instance_id
                                       and l.wait_key = t.wait_key
                 where t.status in ('OPEN', 'IN_PROGRESS') and (t.tenant, t.task_id) > (?, ?)
                   and (t.due_at <= clock_timestamp() or l.state <> 'REGISTERED'
                        or i.status in ('CANCEL_REQUESTED', 'CANCELLED', 'COMPLETED', 'FAILED'))
                 order by t.tenant, t.task_id limit ?
                """)) {
            return page(select, after, limit);
        }
    }

    /**
     * Active tasks that somebody has had for too long, in key order after {@code after}: their time for an escalation passed
     * since the last change. Leaves out those with nobody else on the path, who would come up again in every sweep.
     */
    List<TaskKey> undecided(Connection connection, TaskKey after, int limit) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select t.tenant, t.task_id
                  from human.task t
                  join human.transition h on h.tenant = t.tenant and h.task_id = t.task_id and h.version = t.version
                 where t.status in ('OPEN', 'IN_PROGRESS') and (t.tenant, t.task_id) > (?, ?)
                   and t.escalate_after_ms is not null
                   and h.occurred_at + t.escalate_after_ms * interval '1 millisecond' <= clock_timestamp()
                   and t.due_at > clock_timestamp()
                   and exists (select 1 from unnest(t.escalation_path) with ordinality as next (person, place)
                                where next.place > t.escalation_level and next.person is distinct from t.assignee_id
                                  and (t.separation = 'NONE' or next.person <> t.initiator_id))
                 order by t.tenant, t.task_id limit ?
                """)) {
            return page(select, after, limit);
        }
    }

    private static List<TaskKey> page(PreparedStatement select, TaskKey after, int limit) throws SQLException {
        select.setString(1, after == null ? "" : after.tenant());
        select.setString(2, after == null ? "" : after.task().value());
        select.setInt(3, limit);
        try (ResultSet rows = select.executeQuery()) {
            List<TaskKey> found = new ArrayList<>();
            while (rows.next()) {
                found.add(new TaskKey(rows.getString(1), Ulid.parse(rows.getString(2))));
            }
            return List.copyOf(found);
        }
    }

    /** Whether this time has passed by the clock of the database, which also checks it. */
    boolean passed(Connection connection, Instant time) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("select ? <= clock_timestamp()")) {
            select.setTimestamp(1, Timestamp.from(time));
            try (ResultSet row = select.executeQuery()) {
                return row.next() && row.getBoolean(1);
            }
        }
    }

    /**
     * How a task ends now that its rows are locked: EXPIRED once its due time passed, CANCELLED when nothing waits for it
     * any more, or empty while it can still be answered. Locks the instance and the wait before the task.
     */
    Optional<HumanTaskStatus> endOf(Connection connection, RetainedHumanTask task) throws SQLException {
        boolean waited;
        try (PreparedStatement select = connection.prepareStatement(
                "select status from task.instance where tenant = ? and id = ? for update")) {
            select.setString(1, task.tenant());
            select.setString(2, task.instanceId().value());
            try (ResultSet row = select.executeQuery()) {
                waited = row.next() && List.of("STARTING", "RUNNING", "WAITING").contains(row.getString(1));
            }
        }
        try (PreparedStatement select = connection.prepareStatement("""
                select state = 'REGISTERED', ? <= clock_timestamp()
                  from inbox.delivery where tenant = ? and instance_id = ? and wait_key = ? for update
                """)) {
            select.setTimestamp(1, Timestamp.from(task.dueAt()));
            select.setString(2, task.tenant());
            select.setString(3, task.instanceId().value());
            select.setString(4, task.waitKey());
            try (ResultSet row = select.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                if (row.getBoolean(2)) {
                    return Optional.of(HumanTaskStatus.EXPIRED);
                }
                return waited && row.getBoolean(1) ? Optional.empty() : Optional.of(HumanTaskStatus.CANCELLED);
            }
        }
    }

    private static HumanTaskAudit.Change audit(HumanTaskTransition next, Ulid instance) {
        return new HumanTaskAudit.Change(next.auditEventId(), next.tenant(), instance, next.taskId(), next.version(),
                next.kind().name().toLowerCase(Locale.ROOT), next.from() == null ? null : next.from().name(),
                next.to().name(), id(next.fromAssignee()), id(next.toAssignee()), next.escalationLevel(), next.actor(),
                next.occurredAt());
    }

    private static RetainedHumanTask task(ResultSet row) throws SQLException {
        long escalateAfter = row.getLong("escalate_after_ms");
        return new RetainedHumanTask(row.getString("tenant"), Ulid.parse(row.getString("task_id")),
                Ulid.parse(row.getString("instance_id")), row.getString("wait_key"), row.getString("occurrence"),
                row.getLong("version"), HumanTaskStatus.valueOf(row.getString("status")), row.getString("title"),
                row.getString("instructions"), subject(row.getString("initiator_kind"), row.getString("initiator_id")),
                subject(row.getString("agent_kind"), row.getString("agent_id")), person(row.getString("assignee_id")),
                RiskTier.valueOf(row.getString("risk_tier")), SeparationObligation.valueOf(row.getString("separation")),
                new PolicyRef(row.getString("policy_id"), row.getString("policy_version")),
                List.of((String[]) row.getArray("escalation_path").getArray()), row.getInt("escalation_level"),
                escalateAfter == 0 ? null : Duration.ofMillis(escalateAfter), row.getTimestamp("created_at").toInstant(),
                row.getTimestamp("changed_at").toInstant(), row.getTimestamp("due_at").toInstant());
    }

    private static HumanTaskTransition transition(ResultSet row) throws SQLException {
        String from = row.getString("from_status");
        String request = row.getString("request_id");
        String policy = row.getString("policy_id");
        return new HumanTaskTransition(row.getString("tenant"), Ulid.parse(row.getString("task_id")),
                row.getLong("version"), HumanTaskTransition.Kind.valueOf(row.getString("kind")),
                from == null ? null : HumanTaskStatus.valueOf(from), HumanTaskStatus.valueOf(row.getString("to_status")),
                person(row.getString("from_assignee")), person(row.getString("to_assignee")),
                row.getInt("escalation_level"), subject(row.getString("actor_kind"), row.getString("actor_id")),
                row.getString("reason"), request == null ? null : Ulid.parse(request),
                row.getString("request_fingerprint"),
                policy == null ? null : new PolicyRef(policy, row.getString("policy_version")),
                Ulid.parse(row.getString("audit_event_id")), row.getTimestamp("occurred_at").toInstant());
    }

    private static Subject subject(String kind, String id) {
        return kind == null ? null : new Subject(SubjectKind.valueOf(kind), id);
    }

    private static Subject person(String id) {
        return id == null ? null : new Subject(SubjectKind.USER, id);
    }

    private static String id(Subject subject) {
        return subject == null ? null : subject.id();
    }
}
