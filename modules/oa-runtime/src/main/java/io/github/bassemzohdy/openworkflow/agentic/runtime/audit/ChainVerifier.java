package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditHash;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditAnchors.Head;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.sql.DataSource;

/**
 * Verifies the audit chains (M15). Reads one chain in sequence order, in a single repeatable-read snapshot together
 * with its head record, and checks: sequence continuity, previous-hash links, each event's hash (through
 * {@link AuditHash}), the number of events against the head, and the last hash against the head.
 *
 * <p>What it detects: a changed row, a deleted row (middle or tail), a reordered row, an inserted row, a changed or
 * removed head record. Someone with owner rights can rewrite the events and the head record together from some point. Only
 * the heads that are kept outside of the database show that ({@link AuditAnchors}).
 */
public final class ChainVerifier {

    /** So many events are in memory at the same time. */
    private static final int PAGE = 1_000;

    private final DataSource dataSource;
    private final AuditAnchors anchors;

    public ChainVerifier(DataSource dataSource) {
        this(dataSource, null);
    }

    /** @param anchors the heads that are kept outside of the database, or null */
    public ChainVerifier(DataSource dataSource, AuditAnchors anchors) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.anchors = anchors;
    }

    /** Verifies one chain. An unknown chain is intact with zero events. */
    public ChainReport verify(String chainId) {
        AuditKeys.requireChainId(chainId);
        return check(chainId, kept().get(chainId)).report();
    }

    /** The ids of all chains that have events, sorted. */
    public List<String> chainIds() {
        List<String> chains = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "select distinct chain_id from audit.event order by chain_id");
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                chains.add(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new AuditStoreException("chains could not be listed", e);
        }
        return chains;
    }

    /** Verifies every chain, also one that only the kept heads know. Used by {@code POST /audit/verify}. */
    public List<ChainReport> verifyAll() {
        return checkAll(kept()).values().stream().map(Checked::report).toList();
    }

    /** The same, and then keeps the heads outside of the database, if that is configured. Used by the scheduled job. */
    List<ChainReport> verifyAllAndKeepHeads(Instant now) {
        Map<String, Head> kept = kept();
        Map<String, Checked> checked = checkAll(kept);
        if (anchors != null) {
            Map<String, Head> heads = new TreeMap<>(kept); // What does not fit any more stays as it was.
            checked.forEach((chain, result) -> {
                if (result.report().intact() && result.head() != null) {
                    heads.put(chain, result.head());
                }
            });
            anchors.keep(heads, now);
        }
        return checked.values().stream().map(Checked::report).toList();
    }

    /** Read before the events. An event that comes later cannot make them wrong. */
    private Map<String, Head> kept() {
        return anchors == null ? Map.of() : anchors.latest();
    }

    private Map<String, Checked> checkAll(Map<String, Head> kept) {
        Set<String> chains = new TreeSet<>(chainIds());
        chains.addAll(kept.keySet());
        Map<String, Checked> checked = new TreeMap<>();
        chains.forEach(chain -> checked.put(chain, check(chain, kept.get(chain))));
        return checked;
    }

    private record Checked(ChainReport report, Head head) {
    }

    private Checked check(String chainId, Head kept) {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false); // Also, without it the driver would read all events at once.
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            try {
                Checked checked = check(connection, chainId, kept);
                connection.commit();
                return checked;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new AuditStoreException("chain " + chainId + " could not be read for verification", e);
        }
    }

    /** The first problem in the order of the events counts, then the recorded head, and then the one that was kept outside. */
    private static Checked check(Connection connection, String chainId, Head kept) throws SQLException {
        Head recorded = readHead(connection, chainId);
        long expected = recorded == null ? 0 : recorded.sequence();
        long count = 0;
        String previous = AuditHash.GENESIS;
        String problem = null;
        long brokenAt = 0;
        String brokenEvent = null;
        String last = null;
        String afterRecorded = null; // The event after the recorded head, which should not exist.
        String keptHash = null; // The hash of the event that the kept head names.
        try (PreparedStatement statement = connection.prepareStatement("select " + AuditRows.EVENT_COLUMNS
                + " from audit.event where chain_id = ? order by seq")) {
            statement.setFetchSize(PAGE);
            statement.setString(1, chainId);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    count++;
                    if (problem != null) {
                        continue;
                    }
                    AuditEvent event = AuditRows.event(rs);
                    problem = AuditHash.problem(event, count, previous);
                    if (problem != null) {
                        brokenAt = count;
                        brokenEvent = event.id().value();
                    }
                    if (count == expected + 1) {
                        afterRecorded = event.id().value();
                    }
                    previous = event.hash();
                    last = event.id().value();
                    if (kept != null && count == kept.sequence()) {
                        keptHash = previous;
                    }
                }
            }
        }
        if (problem == null && recorded == null && count > 0) {
            problem = "chain has events but no head record";
            brokenAt = 1;
            brokenEvent = afterRecorded;
        } else if (problem == null && count != expected) {
            problem = "event count " + count + " does not match the recorded head at sequence " + expected;
            brokenAt = Math.min(expected, count) + 1;
            brokenEvent = afterRecorded;
        } else if (problem == null && recorded != null && !previous.equals(recorded.hash())) {
            problem = "last hash does not match the recorded head";
            brokenAt = count;
            brokenEvent = last;
        } else if (problem == null && kept != null && count < kept.sequence()) {
            problem = "events are missing: the head that was kept outside of the database has sequence " + kept.sequence();
            brokenAt = count + 1;
        } else if (problem == null && kept != null && !kept.hash().equals(keptHash)) {
            problem = "this event or an earlier one was changed: it does not match the head that was kept outside of the database";
            brokenAt = kept.sequence();
        }
        return new Checked(problem == null ? ChainReport.intact(chainId, count)
                : ChainReport.broken(chainId, count, brokenAt, brokenEvent, problem), count == 0 ? null : new Head(count, previous));
    }

    /** The last record of the head log, or null: the sequence and hash the chain must end at. */
    private static Head readHead(Connection connection, String chainId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "select seq, hash from audit.head_log where chain_id = ? order by seq desc limit 1")) {
            statement.setString(1, chainId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? new Head(rs.getLong("seq"), rs.getString("hash")) : null;
            }
        }
    }
}
