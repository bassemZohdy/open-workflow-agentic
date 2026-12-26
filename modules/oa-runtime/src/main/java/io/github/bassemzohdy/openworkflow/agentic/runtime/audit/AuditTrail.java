package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditHash;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;

/**
 * Appends events to the hash chains in {@code audit.event} (M15, plan section 2).
 *
 * <p><b>Concurrency.</b> One append runs in one transaction. It first takes a transaction-scoped advisory lock on its
 * chain ({@code pg_advisory_xact_lock(hashtextextended(chain, 0))}), reads the head (the last sequence and hash), seals
 * the event on that head, inserts it, inserts the head into the insert-only {@code audit.head_log}, and commits. The
 * lock is held until the commit, so the next append on the same chain sees the new head and no sequence number is
 * skipped or reused. Appends to different chains do not wait for each other unless their lock keys collide. Twenty
 * concurrent appenders to one chain produce a gap-free, correctly linked chain (see {@code AuditConcurrencyTest}).
 *
 * <p><b>Groups.</b> The lock makes all processes append one after the other, so the time that one transaction needs would
 * limit the whole platform. Events for one chain that are waiting in this process at the same time therefore share a
 * transaction, in the order in which they came. Each caller returns only after the commit of its event.
 */
public final class AuditTrail implements AuditSink {

    private static final String LOCK = "select pg_advisory_xact_lock(hashtextextended(?, 0))";
    private static final String HEAD = "select seq, hash from audit.event where chain_id = ? order by seq desc limit 1";
    private static final String INSERT_EVENT = "insert into audit.event (event_id, attributes, seq, occurred_at, "
            + "actor_kind, actor_id, event_type, resource_type, resource_id, previous_hash, hash) "
            + "values (?, cast(? as jsonb), ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_HEAD = "insert into audit.head_log (chain_id, seq, hash) values (?, ?, ?)";

    /** The most events in one transaction. */
    static final int GROUP = 100;
    /** Of classes 22 and 23: the event itself cannot be stored. */
    private static final Pattern REFUSED = Pattern.compile("2[23]...");

    /** An event that waits for its turn, and then its result. Written under the lock of its line. */
    private static final class Waiting {
        final String chain;
        final AuditEvent draft;
        AuditEvent stored;
        RuntimeException failure;

        Waiting(String chain, AuditEvent draft) {
            this.chain = chain;
            this.draft = draft;
        }

        boolean isDone() {
            return stored != null || failure != null;
        }
    }

    /** Whoever has the lock appends what waits, also for the others. */
    private static final class Line extends ReentrantLock {
        final Queue<Waiting> waiting = new ConcurrentLinkedQueue<>();

        Line() {
            super(true); // Otherwise a busy thread takes the next turn too, alone, and the others wait for long.
        }
    }

    private final DataSource dataSource;
    /** Several chains can share one, because callers can name any number of chains. */
    private final Line[] lines = Stream.generate(Line::new).limit(16).toArray(Line[]::new);

    public AuditTrail(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public void record(AuditEvent event) {
        append(event);
    }

    /**
     * Seals {@code draft} onto the end of its chain and commits it.
     *
     * @return the stored event, with its sequence, previous hash and hash
     * @throws AuditStoreException when the append failed; a failed commit call can still follow a real commit (the reply
     *                             can be lost), so the caller must not assume nothing was recorded
     */
    public AuditEvent append(AuditEvent draft) {
        Objects.requireNonNull(draft, "draft");
        Waiting mine = new Waiting(AuditKeys.chainOf(draft.attributes()), draft);
        Line line = lines[Math.floorMod(mine.chain.hashCode(), lines.length)];
        line.waiting.add(mine);
        line.lock();
        try {
            while (!mine.isDone()) {
                appendGroup(next(line, mine.chain));
            }
        } finally {
            line.unlock();
        }
        if (mine.failure != null) {
            throw mine.failure;
        }
        return mine.stored;
    }

    private static List<Waiting> next(Line line, String chain) {
        List<Waiting> group = new ArrayList<>();
        for (Iterator<Waiting> all = line.waiting.iterator(); all.hasNext() && group.size() < GROUP;) {
            Waiting one = all.next();
            if (one.chain.equals(chain)) {
                all.remove();
                group.add(one);
            }
        }
        return group;
    }

    /** Every event of the group has its result afterwards. */
    private void appendGroup(List<Waiting> group) {
        try {
            List<AuditEvent> stored = commit(group);
            for (int i = 0; i < stored.size(); i++) {
                group.get(i).stored = stored.get(i);
            }
        } catch (Refused refused) {
            if (group.size() > 1) {
                group.forEach(one -> appendGroup(List.of(one))); // Nothing is stored. Only the bad one may fail.
            } else {
                fail(group, refused.getCause());
            }
        } catch (SQLException | RuntimeException | Error failed) {
            fail(group, failed);
        }
    }

    private static void fail(List<Waiting> group, Throwable cause) {
        for (Waiting one : group) {
            // One for each, because each caller throws its own.
            one.failure = new AuditStoreException("audit event could not be recorded in chain " + one.chain, cause);
        }
    }

    /** The database does not accept an event of the group, and has stored none of them. */
    private static final class Refused extends Exception {
        Refused(Throwable cause) {
            super(cause);
        }
    }

    private List<AuditEvent> commit(List<Waiting> group) throws SQLException, Refused {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            boolean committing = false;
            try {
                List<AuditEvent> stored = appendInTransaction(connection, group.getFirst().chain,
                        group.stream().map(one -> one.draft).toList());
                committing = true;
                connection.commit();
                return stored;
            } catch (SQLException | RuntimeException e) {
                rollbackQuietly(connection, e);
                // After a commit without an answer nobody knows what is stored, so nothing is tried again.
                boolean refused = !committing && (!(e instanceof SQLException sql)
                        || REFUSED.matcher(String.valueOf(sql.getSQLState())).matches());
                if (refused) {
                    throw new Refused(e);
                }
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        }
    }

    /** Seals and inserts one event on the chain head inside the caller's transaction (also used by {@link AuditAppendOnce}). */
    static AuditEvent appendInTransaction(Connection connection, String chain, AuditEvent draft) throws SQLException {
        return appendInTransaction(connection, chain, List.of(draft)).getFirst();
    }

    private static List<AuditEvent> appendInTransaction(Connection connection, String chain, List<AuditEvent> drafts)
            throws SQLException {
        lock(connection, chain);
        long previousSequence = 0;
        String previousHash = AuditHash.GENESIS;
        try (PreparedStatement head = connection.prepareStatement(HEAD)) {
            head.setString(1, chain);
            try (ResultSet rs = head.executeQuery()) {
                if (rs.next()) {
                    previousSequence = rs.getLong("seq");
                    previousHash = rs.getString("hash");
                }
            }
        }
        List<AuditEvent> sealed = new ArrayList<>();
        for (AuditEvent draft : drafts) {
            AuditEvent event = AuditHash.seal(new AuditEvent(
                    draft.id(),
                    ++previousSequence,
                    draft.occurredAt().truncatedTo(ChronoUnit.MICROS),
                    draft.actor(),
                    draft.action(),
                    draft.resourceType(),
                    draft.resourceId(),
                    draft.attributes(),
                    previousHash,
                    AuditHash.GENESIS));
            previousHash = event.hash();
            sealed.add(event);
        }
        insertEvents(connection, chain, sealed);
        insertHeads(connection, chain, sealed);
        return sealed;
    }

    private static void lock(Connection connection, String chain) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement(LOCK)) {
            lock.setString(1, chain);
            lock.execute();
        }
    }

    private static void insertEvents(Connection connection, String chain, List<AuditEvent> events) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(INSERT_EVENT)) {
            for (AuditEvent event : events) {
                Map<String, String> attributes = event.attributes();
                if (!chain.equals(AuditKeys.chainOf(attributes))) {
                    throw new IllegalStateException("chain mismatch while appending");
                }
                insert.setString(1, event.id().value());
                insert.setString(2, AuditRows.toJson(attributes));
                insert.setLong(3, event.sequence());
                insert.setObject(4, AuditRows.offset(event.occurredAt()));
                insert.setString(5, event.actor().kind().name());
                insert.setString(6, event.actor().id());
                insert.setString(7, event.action());
                insert.setString(8, event.resourceType());
                insert.setString(9, event.resourceId());
                insert.setString(10, event.previousHash());
                insert.setString(11, event.hash());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static void insertHeads(Connection connection, String chain, List<AuditEvent> events) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(INSERT_HEAD)) {
            for (AuditEvent event : events) {
                insert.setString(1, chain);
                insert.setLong(2, event.sequence());
                insert.setString(3, event.hash());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static void rollbackQuietly(Connection connection, Exception cause) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            cause.addSuppressed(rollbackFailure);
        }
    }
}
