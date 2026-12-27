package io.github.bassemzohdy.openworkflow.agentic.runtime.operations;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import io.github.bassemzohdy.openworkflow.agentic.runtime.outbox.TaskViewQuery;
import io.github.bassemzohdy.openworkflow.agentic.runtime.outbox.TaskViewRow;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * The read side of the inspect operation (WP-105d): the projection row, the progress, the outbox state, the repair
 * events and the received events of one instance. Read-only; it writes nothing and takes no lock.
 */
@ApplicationScoped
public class InstanceInspection {

    /** The most recent repair events returned by one inspection. */
    static final int MAX_REPAIRS = 100;

    /** The most unused events returned by one inspection. */
    static final int MAX_EVENTS = 100;

    /** The most recent finished steps, and the most open items of each kind, returned by one inspection. */
    static final int MAX_STEPS = 100;

    private final DataSource dataSource;
    private final TaskViewQuery views;

    @Inject
    public InstanceInspection(DataSource dataSource, TaskViewQuery views) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.views = Objects.requireNonNull(views, "views");
    }

    /** The projection row of the instance, or null when the projector has not applied it yet. */
    public Map<String, Object> taskView(String tenant, String instanceId) {
        Optional<TaskViewRow> row = views.byInstance(tenant, instanceId);
        if (row.isEmpty()) {
            return null;
        }
        TaskViewRow view = row.get();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceStatus", view.instanceStatus());
        out.put("instanceVersion", view.instanceVersion());
        out.put("agentTaskId", view.agentTaskId());
        out.put("agentTaskStatus", view.agentTaskStatus());
        out.put("waitingForHuman", view.waitingForHuman());
        out.put("lastReason", view.lastReason());
        out.put("lastTransitionAt", text(view.lastTransitionAt()));
        out.put("lastOutboxId", view.lastOutboxId());
        out.put("updatedAt", text(view.updatedAt()));
        return out;
    }

    /**
     * The outbox rows of the instance: how many are not published yet, how many have failed, and the last failure
     * (event type and exception class name, never a message). The projection lags by these rows.
     */
    public Map<String, Object> outbox(String instanceId) {
        return Transactions.inTransaction(dataSource, connection -> {
            Map<String, Object> out = new LinkedHashMap<>();
            try (PreparedStatement count = connection.prepareStatement("""
                    select count(*) filter (where published_at is null) as unpublished,
                           count(*) filter (where failed_at is not null) as failed
                      from task.outbox where partition_key = ?
                    """)) {
                count.setString(1, instanceId);
                try (ResultSet rs = count.executeQuery()) {
                    rs.next();
                    out.put("unpublished", rs.getLong("unpublished"));
                    out.put("failed", rs.getLong("failed"));
                }
            }
            try (PreparedStatement last = connection.prepareStatement("""
                    select event_type, last_error, failed_at from task.outbox
                     where partition_key = ? and failed_at is not null
                     order by id desc limit 1
                    """)) {
                last.setString(1, instanceId);
                try (ResultSet rs = last.executeQuery()) {
                    if (rs.next()) {
                        out.put("lastFailedEventType", rs.getString("event_type"));
                        out.put("lastError", rs.getString("last_error"));
                        out.put("lastFailedAt", text(instant(rs.getTimestamp("failed_at"))));
                    }
                }
            }
            return out;
        });
    }

    /** The most recent repair events about the instance, oldest first. */
    public List<Map<String, Object>> repairs(String instanceId) {
        return Transactions.inTransaction(dataSource, connection -> {
            List<Map<String, Object>> events = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement("""
                    select kind, outcome, detail, actor_id, occurred_at from (
                        select id, kind, outcome, detail, actor_id, occurred_at
                          from task.repair_event where subject = ?
                         order by id desc limit ?) recent
                     order by id
                    """)) {
                select.setString(1, instanceId);
                select.setInt(2, MAX_REPAIRS);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> event = new LinkedHashMap<>();
                        event.put("kind", rs.getString("kind"));
                        event.put("outcome", rs.getString("outcome"));
                        event.put("detail", rs.getString("detail"));
                        event.put("actor", rs.getString("actor_id"));
                        event.put("occurredAt", text(instant(rs.getTimestamp("occurred_at"))));
                        events.add(event);
                    }
                }
            }
            return events;
        });
    }

    /**
     * The identity the instance runs under, as identifiers: subject, grant, correlation id, and whether it waits for
     * re-authorization (and why, and since when). Null when the instance carries no authority row. No token or secret is
     * ever stored, so none can appear here (docs/identity.md section 7).
     */
    public Map<String, Object> authority(String instanceId) {
        return Transactions.inTransaction(dataSource, connection -> {
            try (PreparedStatement select = connection.prepareStatement("""
                    select subject_kind, subject_id, grant_id, correlation_id, state, state_reason, state_since
                      from identity.instance_authority where instance_id = ?
                    """)) {
                select.setString(1, instanceId);
                try (ResultSet rs = select.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("subjectKind", rs.getString("subject_kind"));
                    out.put("subject", rs.getString("subject_id"));
                    out.put("grantId", rs.getString("grant_id"));
                    out.put("correlationId", rs.getString("correlation_id"));
                    out.put("state", rs.getString("state"));
                    out.put("reason", rs.getString("state_reason"));
                    out.put("since", text(instant(rs.getTimestamp("state_since"))));
                    return out;
                }
            }
        });
    }

    /**
     * How many events the instance has received, and the latest of those that no step has used, oldest first. A step can
     * still take one until {@code usableUntil}. Those that an operator has set aside are listed on their own. Without their
     * content, which can be anything.
     */
    public Map<String, Object> events(String tenant, String instanceId) {
        return Transactions.inTransaction(dataSource, connection -> {
            Map<String, Object> out = new LinkedHashMap<>();
            List<Map<String, Object>> unused = new ArrayList<>();
            List<Map<String, Object>> setAside = new ArrayList<>();
            // One statement, so that the numbers and the list belong together.
            try (PreparedStatement select = connection.prepareStatement("""
                    with event as (
                        select m.*, exists (select 1 from inbox.signal g where g.tenant = m.tenant and g.source = m.source
                                             and g.event_id = m.event_id)
                                 or exists (select 1 from inbox.listen_item i where i.tenant = m.tenant and i.source = m.source
                                             and i.event_id = m.event_id) as used,
                               a.set_aside_at, a.operator_kind, a.operator_id, a.reason
                          from inbox.message m left join inbox.set_aside a using (tenant, source, event_id) where m.tenant = ? and m.instance_id = ?),
                    total as (select count(*) as received, count(*) filter (where not used and set_aside_at is null) as unused,
                                     count(set_aside_at) as set_aside from event)
                    select t.received, t.unused, t.set_aside, e.* from total t left join (
                        (select * from event where not used and set_aside_at is null order by sequence desc limit ?)
                        union all
                        (select * from event where set_aside_at is not null order by sequence desc limit ?)) e on true
                     order by e.sequence
                    """)) {
                select.setString(1, tenant);
                select.setString(2, instanceId);
                select.setInt(3, MAX_EVENTS);
                select.setInt(4, MAX_EVENTS);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        out.put("received", rs.getLong("received"));
                        out.put("unused", rs.getLong("unused"));
                        out.put("setAside", rs.getLong("set_aside"));
                        if (rs.getString("event_id") != null) {
                            Map<String, Object> event = new LinkedHashMap<>();
                            event.put("step", rs.getString("correlation_key"));
                            event.put("type", rs.getString("type"));
                            event.put("source", rs.getString("source"));
                            event.put("id", rs.getString("event_id"));
                            event.put("receivedAt", text(instant(rs.getTimestamp("received_at"))));
                            if (rs.getTimestamp("set_aside_at") == null) {
                                event.put("usableUntil", text(instant(rs.getTimestamp("retain_until"))));
                                unused.add(event);
                            } else {
                                event.put("setAsideAt", text(instant(rs.getTimestamp("set_aside_at"))));
                                event.put("setAsideBy", rs.getString("operator_id"));
                                event.put("reason", rs.getString("reason"));
                                setAside.add(event);
                            }
                        }
                    }
                }
            }
            out.put("latestUnused", unused);
            out.put("latestSetAside", setAside);
            return out;
        });
    }

    /**
     * Calls through the effect ledger that somebody has to look at, also after the end of the workflow: nobody knows whether
     * they were done, or they were done and the service refused to undo them. After the end of the workflow, a call that a
     * process did not finish belongs to them as well. The latest ones, oldest first. {@code key} is what the service got with
     * the call.
     */
    public List<Map<String, Object>> unresolvedCalls(String tenant, String instanceId) {
        return Transactions.inTransaction(dataSource, connection -> {
            List<Map<String, Object>> calls = new ArrayList<>();
            try (PreparedStatement select = connection.prepareStatement("""
                    select * from (
                        select l.node_id, l.target, l.state, l.idempotency_key, u.compensation_node,
                               coalesce(m.first_seen, l.recorded_at) as since
                          from effect.audit_scope a join effect.ledger l using (thread_name, node_id, idempotency_key)
                          join task.instance i on i.id = a.registry_instance_id
                          left join effect.manual_resolution m on m.thread_name = l.thread_name and m.node_id = l.node_id
                               and m.idempotency_key = l.idempotency_key and m.closed_at is null
                          left join effect.compensation u on u.thread_name = l.thread_name and u.node_id = l.node_id
                               and u.idempotency_key = l.idempotency_key
                         where a.tenant = ? and a.registry_instance_id = ? and (m.first_seen is not null
                               or l.state = 'INTENDED' and l.attempted and i.status in ('COMPLETED', 'FAILED', 'CANCELLED'))
                         order by since desc, l.node_id limit ?) latest
                     order by since, node_id
                    """)) {
                select.setString(1, tenant);
                select.setString(2, instanceId);
                select.setInt(3, MAX_STEPS);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> call = new LinkedHashMap<>();
                        call.put("step", rs.getString("node_id"));
                        call.put("key", rs.getString("idempotency_key"));
                        call.put("target", rs.getString("target"));
                        call.put("problem", rs.getString("state").equals("INTENDED") ? "outcome unknown" : "not undone");
                        call.put("undoneBy", rs.getString("compensation_node"));
                        call.put("since", text(instant(rs.getTimestamp("since"))));
                        calls.add(call);
                    }
                }
            }
            return calls;
        });
    }

    /**
     * How far the workflow is: the latest finished runs of its steps, oldest first, and what is still open. A group of steps
     * is a step as well, and finishes after those in it. {@code next} is the step that the engine goes to from there. Null
     * if the engine has no records of the workflow, because it has not begun or has ended. Steps have names from the
     * definition. What they work with is not shown.
     */
    public Map<String, Object> progress(String tenant, String instanceId, String engineInstanceId) {
        return Transactions.inTransaction(dataSource, connection -> {
            Map<String, Object> out = new LinkedHashMap<>();
            List<Map<String, Object>> steps = new ArrayList<>();
            // A task_type of 1 is a completed run. The order of the records does not depend on the clocks of the computers.
            try (PreparedStatement select = connection.prepareStatement("""
                    with done as (
                        select t.jsonpointer, t.iteration, t.instant, t.nextposition, p.record_order
                          from public.workflowinstanceentity w
                          join task.step_place p on p.application_id = w.applicationid and p.workflow_id = w.instanceid
                          join public.taskinfoentity t on t.applicationid = p.application_id and t.task_type = 1
                               and t.workflowinstanceid = p.workflow_id and t.jsonpointer = p.position and t.iteration = p.number
                         where w.instanceid = ?)
                    select (select count(*) from done) as finished, d.*
                      from public.workflowinstanceentity w
                      left join (select * from done order by record_order desc limit ?) d on true
                     where w.instanceid = ?
                     order by d.record_order
                    """)) {
                select.setString(1, engineInstanceId);
                select.setInt(2, MAX_STEPS);
                select.setString(3, engineInstanceId);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        out.put("finished", rs.getLong("finished"));
                        if (rs.getString("jsonpointer") != null) {
                            Map<String, Object> step = new LinkedHashMap<>();
                            step.put("step", rs.getString("jsonpointer"));
                            step.put("run", rs.getInt("iteration"));
                            step.put("finishedAt", text(instant(rs.getTimestamp("instant"))));
                            step.put("next", rs.getString("nextposition"));
                            steps.add(step);
                        }
                    }
                }
            }
            if (out.isEmpty()) {
                return null;
            }
            out.put("latestSteps", steps);
            List<Map<String, Object>> open = new ArrayList<>();
            humanTasks(connection, tenant, instanceId, open);
            serviceCalls(connection, tenant, instanceId, open);
            nextAttempts(connection, engineInstanceId, open);
            pauses(connection, engineInstanceId, open);
            out.put("open", open);
            return out;
        });
    }

    private static void humanTasks(Connection connection, String tenant, String instanceId, List<Map<String, Object>> open)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select w.task_position, t.task_id, t.status, t.created_at, t.due_at
                  from human.task t join inbox.wait_profile w using (tenant, instance_id, wait_key)
                 where t.tenant = ? and t.instance_id = ? and t.status in ('OPEN', 'IN_PROGRESS')
                 order by t.created_at, t.task_id limit ?
                """)) {
            select.setString(1, tenant);
            select.setString(2, instanceId);
            select.setInt(3, MAX_STEPS);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> item = open("human task", rs.getString("task_position"), rs.getTimestamp("created_at"));
                    item.put("humanTask", rs.getString("task_id"));
                    item.put("status", rs.getString("status"));
                    item.put("until", text(instant(rs.getTimestamp("due_at"))));
                    open.add(item);
                }
            }
        }
    }

    /**
     * Calls through the effect ledger whose outcome is not known (yet). The workflow does not have to wait for it: after a
     * time limit it goes on, and the outcome stays open.
     */
    private static void serviceCalls(Connection connection, String tenant, String instanceId, List<Map<String, Object>> open)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select l.node_id, l.target, l.created_at, m.first_seen
                  from effect.audit_scope a join effect.ledger l using (thread_name, node_id, idempotency_key)
                  left join effect.manual_resolution m on m.thread_name = l.thread_name and m.node_id = l.node_id
                       and m.idempotency_key = l.idempotency_key and m.closed_at is null
                 where a.tenant = ? and a.registry_instance_id = ? and l.state = 'INTENDED'
                 order by l.created_at, l.node_id limit ?
                """)) {
            select.setString(1, tenant);
            select.setString(2, instanceId);
            select.setInt(3, MAX_STEPS);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> item = open("service call", rs.getString("node_id"), rs.getTimestamp("created_at"));
                    item.put("target", rs.getString("target"));
                    item.put("unknownSince", text(instant(rs.getTimestamp("first_seen"))));
                    open.add(item);
                }
            }
        }
    }

    /** Steps that wait for a time. */
    private static void pauses(Connection connection, String engineInstanceId, List<Map<String, Object>> open)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select position, ends_at from task.pause where workflow_id = ? and ends_at > clock_timestamp()
                 order by 2, 1 limit ?
                """)) {
            select.setString(1, engineInstanceId);
            select.setInt(2, MAX_STEPS);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> item = open("pause", rs.getString("position"), null);
                    item.put("until", text(instant(rs.getTimestamp("ends_at"))));
                    open.add(item);
                }
            }
        }
    }

    /** Steps that have failed and are repeated later. */
    private static void nextAttempts(Connection connection, String engineInstanceId, List<Map<String, Object>> open)
            throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("""
                select position, max(next_attempt_at) as next_attempt_at from task.handled_failure
                 where workflow_id = ? and next_attempt_at > clock_timestamp()
                 group by position, number order by 2, 1 limit ?
                """)) {
            select.setString(1, engineInstanceId);
            select.setInt(2, MAX_STEPS);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> item = open("next attempt", rs.getString("position"), null);
                    item.put("until", text(instant(rs.getTimestamp("next_attempt_at"))));
                    open.add(item);
                }
            }
        }
    }

    private static Map<String, Object> open(String kind, String step, Timestamp since) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("kind", kind);
        item.put("step", step);
        if (since != null) {
            item.put("since", text(since.toInstant()));
        }
        return item;
    }

    private static Instant instant(Timestamp timestamp) throws SQLException {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /** The instant as text, or null. Responses carry times as RFC 3339 text. */
    static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
