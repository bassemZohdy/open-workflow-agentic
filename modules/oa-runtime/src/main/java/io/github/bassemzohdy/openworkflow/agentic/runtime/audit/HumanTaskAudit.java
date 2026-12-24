package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditDraftFingerprint;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditHash;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Audit of a human task change that is not a decision (a decision has {@link HumanDecisionAudit}). The event is appended
 * in the caller's transaction, so the change and its record commit together or not at all.
 *
 * <p>It says who changed which task and who holds it now. The person's reason, the task's text and any decision content
 * are not audited.
 */
public final class HumanTaskAudit {

    /** The audit chain of every human task event. */
    static final String CHAIN = "human";
    static final String RESOURCE_TYPE = "human-task";

    /**
     * The facts of one change.
     *
     * @param id               id of the audit event
     * @param verb             what happened, for example {@code reassigned}; the event is {@code human.task.<verb>}
     * @param version          the task version the change produced
     * @param from             the status before, or null when the task was opened
     * @param previousAssignee who held the task before, or null
     * @param assignee         who holds it now, or null
     */
    public record Change(Ulid id, String tenant, Ulid instance, Ulid task, long version, String verb, String from,
                         String to, String previousAssignee, String assignee, int escalationLevel, Subject actor,
                         Instant occurredAt) {

        public Change {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(tenant, "tenant");
            Objects.requireNonNull(instance, "instance");
            Objects.requireNonNull(task, "task");
            Objects.requireNonNull(verb, "verb");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(occurredAt, "occurredAt");
            if (!occurredAt.equals(occurredAt.truncatedTo(ChronoUnit.MICROS))) {
                throw new IllegalArgumentException("audit time must be microsecond-exact");
            }
        }

        private AuditEvent draft() {
            Map<String, String> attributes = new TreeMap<>();
            attributes.put(AuditKeys.CHAIN, CHAIN);
            attributes.put(AuditKeys.TENANT, tenant);
            attributes.put(AuditKeys.INSTANCE, instance.value());
            attributes.put("human.version", Long.toString(version));
            attributes.put("human.to", to);
            attributes.put("human.escalation-level", Integer.toString(escalationLevel));
            putIfPresent(attributes, "human.from", from);
            putIfPresent(attributes, "human.previous-assignee", previousAssignee);
            putIfPresent(attributes, "human.assignee", assignee);
            return AuditDraft.of(id, occurredAt, actor, "human.task." + verb, RESOURCE_TYPE, task.value(), attributes);
        }
    }

    private HumanTaskAudit() {
    }

    /** Appends the event in the supplied transaction without committing it. */
    public static void append(Connection connection, Change change) throws SQLException {
        Objects.requireNonNull(change, "change");
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("an existing transaction is required");
        }
        AuditTrail.appendInTransaction(connection, CHAIN, change.draft());
    }

    /** Whether the stored event says exactly this and is sealed in its chain. Not a check of the whole chain. */
    public static boolean matches(Connection connection, Change change) throws SQLException {
        return matches(connection, change.draft());
    }

    static boolean matches(Connection connection, AuditEvent expected) throws SQLException {
        AuditEvent stored;
        try (var select = connection.prepareStatement(
                "select " + AuditRows.EVENT_COLUMNS + " from audit.event where event_id = ?")) {
            select.setString(1, expected.id().value());
            try (var rows = select.executeQuery()) {
                if (!rows.next()) {
                    return false;
                }
                stored = AuditRows.event(rows);
            }
        }
        if (!AuditDraftFingerprint.of(expected).equals(AuditDraftFingerprint.of(stored))
                || !AuditHash.compute(stored).equals(stored.hash())) {
            return false;
        }
        try (var select = connection.prepareStatement("select hash from audit.head_log where chain_id = ? and seq = ?")) {
            select.setString(1, CHAIN);
            select.setLong(2, stored.sequence());
            try (var rows = select.executeQuery()) {
                return rows.next() && stored.hash().equals(rows.getString(1));
            }
        }
    }

    private static void putIfPresent(Map<String, String> attributes, String key, String value) {
        if (value != null) {
            attributes.put(key, value);
        }
    }
}
