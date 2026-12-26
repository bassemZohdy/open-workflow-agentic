package io.github.bassemzohdy.openworkflow.agentic.runtime.operations;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import io.github.bassemzohdy.openworkflow.agentic.runtime.outbox.TaskViewQuery;
import io.github.bassemzohdy.openworkflow.agentic.runtime.outbox.TaskViewRow;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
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
 * The read side of the inspect operation (WP-105d): the projection row, the outbox state, the repair events and
 * the received events of one instance. Read-only; it writes nothing and takes no lock.
 */
@ApplicationScoped
public class InstanceInspection {

    /** The most recent repair events returned by one inspection. */
    static final int MAX_REPAIRS = 100;

    /** The most unused events returned by one inspection. */
    static final int MAX_EVENTS = 100;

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
     * still take one until {@code usableUntil}. Without their content, which can be anything.
     */
    public Map<String, Object> events(String tenant, String instanceId) {
        return Transactions.inTransaction(dataSource, connection -> {
            Map<String, Object> out = new LinkedHashMap<>();
            List<Map<String, Object>> unused = new ArrayList<>();
            // One statement, so that the numbers and the list belong together.
            try (PreparedStatement select = connection.prepareStatement("""
                    with event as (
                        select m.*, exists (select 1 from inbox.signal g where g.tenant = m.tenant and g.source = m.source
                                             and g.event_id = m.event_id)
                                 or exists (select 1 from inbox.listen_item i where i.tenant = m.tenant and i.source = m.source
                                             and i.event_id = m.event_id) as used
                          from inbox.message m where m.tenant = ? and m.instance_id = ?),
                    total as (select count(*) as received, count(*) filter (where not used) as unused from event)
                    select t.received, t.unused, e.* from total t left join (
                        select sequence, correlation_key, type, source, event_id, received_at, retain_until
                          from event where not used order by sequence desc limit ?) e on true
                     order by e.sequence
                    """)) {
                select.setString(1, tenant);
                select.setString(2, instanceId);
                select.setInt(3, MAX_EVENTS);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        out.put("received", rs.getLong("received"));
                        out.put("unused", rs.getLong("unused"));
                        if (rs.getString("event_id") != null) {
                            Map<String, Object> event = new LinkedHashMap<>();
                            event.put("step", rs.getString("correlation_key"));
                            event.put("type", rs.getString("type"));
                            event.put("source", rs.getString("source"));
                            event.put("id", rs.getString("event_id"));
                            event.put("receivedAt", text(instant(rs.getTimestamp("received_at"))));
                            event.put("usableUntil", text(instant(rs.getTimestamp("retain_until"))));
                            unused.add(event);
                        }
                    }
                }
            }
            out.put("latestUnused", unused);
            return out;
        });
    }

    private static Instant instant(Timestamp timestamp) throws SQLException {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /** The instant as text, or null. Responses carry times as RFC 3339 text. */
    static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
