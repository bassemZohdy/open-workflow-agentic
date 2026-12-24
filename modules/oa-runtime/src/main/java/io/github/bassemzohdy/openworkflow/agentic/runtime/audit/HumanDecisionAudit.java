package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;

/** Audit of a human decision, appended in the decision's own transaction; never commits the caller's connection. */
public final class HumanDecisionAudit {
    private HumanDecisionAudit() { }

    private static AuditEvent draft(HumanDecision decision, Ulid instance, Instant occurredAt) {
        return AuditDraft.of(decision.id(), occurredAt, decision.actor(), "human.decision.recorded", HumanTaskAudit.RESOURCE_TYPE,
                decision.taskId().value(), Map.of(AuditKeys.CHAIN, HumanTaskAudit.CHAIN, AuditKeys.TENANT, decision.tenant(),
                        AuditKeys.INSTANCE, instance.value(), "human.expected-version", Long.toString(decision.expectedVersion()),
                        "human.outcome", decision.outcome().name()));
    }

    /** Appends a non-sensitive transition fact in the supplied transaction, without committing it. */
    public static void append(Connection connection, HumanDecision decision, Ulid instance, Instant occurredAt)
            throws SQLException {
        Objects.requireNonNull(connection); Objects.requireNonNull(decision); Objects.requireNonNull(instance);
        Objects.requireNonNull(occurredAt);
        if (connection.getAutoCommit()) throw new IllegalArgumentException("an existing transaction is required");
        if (!occurredAt.equals(occurredAt.truncatedTo(ChronoUnit.MICROS))) {
            throw new IllegalArgumentException("audit time must be microsecond-exact");
        }
        AuditTrail.appendInTransaction(connection, HumanTaskAudit.CHAIN, draft(decision, instance, occurredAt));
    }

    /** Checks the stored event and its retained head entry, not the entire chain or current authority. */
    public static boolean matches(Connection connection, HumanDecision decision, Ulid instance, Instant occurredAt)
            throws SQLException {
        Objects.requireNonNull(connection); Objects.requireNonNull(decision); Objects.requireNonNull(instance);
        Objects.requireNonNull(occurredAt);
        return HumanTaskAudit.matches(connection, draft(decision, instance, occurredAt));
    }
}
