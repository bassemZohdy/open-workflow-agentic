package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxMessage;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTask;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import javax.sql.DataSource;

/**
 * The events that waiting steps took from the inbox. A step takes an event for one of its waits. From then on nobody else gets
 * the event, and the step finds it again after a restart. A run of a step can end before the event has an effect, for
 * example by its time limit. Then the next run of the same step can take the event over.
 *
 * <p>A step that only waits is not recorded here. Having taken an event is no permission to wake the step.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class TakenEvents {

    /**
     * An event that a step took and that has had no effect yet.
     *
     * @param waitKey      the wait for which it was taken
     * @param filterDigest the filter of that wait
     * @param sequence     its place in the order of receipt
     */
    record Taken(String waitKey, String filterDigest, long sequence, InboxMessage message) {
    }

    enum Outcome {
        /** The event belongs to the wait. */
        TAKEN,
        /** The workflow does not run now: it is still being started, or it ends. */
        NOT_NOW,
        /** Somebody else took the event, or it has expired. */
        GONE
    }

    private final DataSource dataSource;
    private final JdbcEventInbox inbox;

    @Inject
    public TakenEvents(DataSource dataSource, JdbcEventInbox inbox) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.inbox = Objects.requireNonNull(inbox, "inbox");
    }

    /**
     * For each wait the place of the newest event that was received for it, or 0. Events before that one cannot follow any
     * more. The waits do not need to be recorded.
     */
    long[] newest(List<InboxWait> waits) {
        return Transactions.inTransaction(dataSource, c -> {
            long[] newest = new long[waits.size()];
            try (PreparedStatement select = c.prepareStatement("""
                    select w.number, m.sequence
                      from unnest(?::text[], ?::text[], ?::text[], ?::text[]) with ordinality
                           as w (tenant, instance_id, correlation_key, type, number)
                     cross join lateral (select e.sequence from inbox.message e
                                          where e.tenant = w.tenant and e.instance_id = w.instance_id
                                            and e.correlation_key = w.correlation_key and e.type = w.type
                                          order by e.sequence desc limit 1) m
                    """)) {
                select.setArray(1, texts(c, waits, InboxWait::tenant));
                select.setArray(2, texts(c, waits, wait -> wait.instanceId().value()));
                select.setArray(3, texts(c, waits, InboxWait::route));
                select.setArray(4, texts(c, waits, InboxWait::eventType));
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        newest[row.getInt("number") - 1] = row.getLong("sequence");
                    }
                }
            }
            return newest;
        });
    }

    private static Array texts(Connection c, List<InboxWait> waits, Function<InboxWait, String> field) throws SQLException {
        return c.createArrayOf("text", waits.stream().map(field).toArray());
    }

    /** What this run of the step, or an earlier one, took without effect, in the order of receipt. */
    List<Taken> of(InboxTask run, String route) {
        return Transactions.inTransaction(dataSource, c -> {
            List<Taken> found = new ArrayList<>();
            try (PreparedStatement select = c.prepareStatement("""
                    select w.wait_key, w.filter_digest, m.*
                      from inbox.wait_profile w
                      join inbox.delivery d on d.tenant = w.tenant and d.instance_id = w.instance_id and d.wait_key = w.wait_key
                      join inbox.signal s on s.tenant = w.tenant and s.instance_id = w.instance_id and s.wait_key = w.wait_key
                      join inbox.message m on m.tenant = s.tenant and m.source = s.source and m.event_id = s.event_id
                     where w.tenant = ? and w.instance_id = ? and w.task_position = ? and w.iteration <= ? and w.route = ?
                       and d.state in ('REGISTERED', 'DISPATCHED')
                       and not exists (select 1 from inbox.checkpoint_receipt r where r.tenant = w.tenant
                                        and r.instance_id = w.instance_id and r.wait_key = w.wait_key)
                     order by m.sequence
                    """)) {
                select.setString(1, run.tenant());
                select.setString(2, run.instanceId().value());
                select.setString(3, run.taskPosition());
                select.setInt(4, run.iteration());
                select.setString(5, route);
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        found.add(new Taken(row.getString("wait_key"), row.getString("filter_digest"),
                                row.getLong("sequence"), JdbcEventInbox.read(row)));
                    }
                }
            }
            return List.copyOf(found);
        });
    }

    /** Takes a received event for the wait, and records the wait with it. */
    Outcome take(InboxWait wait, InboxMessage message) {
        return Transactions.inTransaction(dataSource, c -> {
            if (!runs(c, wait)) {
                return Outcome.NOT_NOW;
            }
            JdbcInboxDispatch.register(c, wait, false);
            if (inbox.matchCandidate(c, wait, message).isPresent()) {
                return Outcome.TAKEN;
            }
            c.rollback(); // A wait without an event is not recorded.
            return Outcome.GONE;
        });
    }

    /** Takes over what an earlier run of the same step took. That run cannot use it any more, not even belatedly. */
    Outcome takeOver(InboxWait wait, Taken earlier) {
        return Transactions.inTransaction(dataSource, c -> {
            if (!runs(c, wait)) {
                return Outcome.NOT_NOW;
            }
            try (PreparedStatement end = c.prepareStatement("""
                    update inbox.delivery d set state = 'EXPIRED'
                     where d.tenant = ? and d.instance_id = ? and d.wait_key = ? and d.state in ('REGISTERED', 'DISPATCHED')
                       and not exists (select 1 from inbox.checkpoint_receipt r where r.tenant = d.tenant
                                        and r.instance_id = d.instance_id and r.wait_key = d.wait_key)
                    """)) {
                route(end, 1, wait, earlier.waitKey());
                if (end.executeUpdate() == 0) {
                    return Outcome.GONE;
                }
            }
            JdbcInboxDispatch.register(c, wait, false);
            try (PreparedStatement move = c.prepareStatement("""
                    update inbox.signal set wait_key = ?, matched_at = clock_timestamp()
                     where tenant = ? and instance_id = ? and wait_key = ? and source = ? and event_id = ?
                    """)) {
                move.setString(1, wait.key());
                route(move, 2, wait, earlier.waitKey());
                move.setString(5, earlier.message().source());
                move.setString(6, earlier.message().eventId());
                if (move.executeUpdate() != 1) {
                    throw new IllegalStateException("the event of the earlier run has changed");
                }
            }
            return Outcome.TAKEN;
        });
    }

    /** Gives an event back that must not reach the step any more. The step can take another one instead. */
    void giveBack(InboxWait wait, InboxMessage message) {
        Transactions.inTransaction(dataSource, c -> {
            JdbcInboxDispatch.instance(c, wait);
            try (PreparedStatement delete = c.prepareStatement("""
                    delete from inbox.signal s
                     where s.tenant = ? and s.instance_id = ? and s.wait_key = ? and s.source = ? and s.event_id = ?
                       and not exists (select 1 from inbox.checkpoint_receipt r where r.tenant = s.tenant
                                        and r.instance_id = s.instance_id and r.wait_key = s.wait_key)
                    """)) {
                route(delete, 1, wait, wait.key());
                delete.setString(4, message.source());
                delete.setString(5, message.eventId());
                return delete.executeUpdate();
            }
        });
    }

    /** Whether the workflow can go on, by the row of its instance. The row stays locked until the transaction ends. */
    private static boolean runs(Connection c, InboxWait wait) throws SQLException {
        JdbcInboxDispatch.Registry instance = JdbcInboxDispatch.instance(c, wait);
        return JdbcEventInbox.listens(instance.status())
                && (instance.deadline() == null || instance.deadline().isAfter(JdbcInboxDispatch.databaseNow(c)));
    }

    private static void route(PreparedStatement statement, int first, InboxWait wait, String waitKey) throws SQLException {
        statement.setString(first, wait.tenant());
        statement.setString(first + 1, wait.instanceId().value());
        statement.setString(first + 2, waitKey);
    }
}
