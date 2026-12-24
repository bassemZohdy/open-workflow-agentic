package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import java.time.Instant;

/**
 * One row of a human task's history: how the task reached {@code version} (table {@code human.transition}).
 *
 * @param from               the status before, or null when the task was opened
 * @param reason             the person's own words, or null. Kept here only, never audited or logged
 * @param requestId          the caller's request, or null for a change by the platform
 * @param requestFingerprint the exact request content, to recognise a repeat; null for a change by the platform
 * @param policy             the access policy that allowed the change, or null for a change by the platform
 */
public record HumanTaskTransition(String tenant, Ulid taskId, long version, Kind kind, HumanTaskStatus from,
                                  HumanTaskStatus to, Subject fromAssignee, Subject toAssignee, int escalationLevel,
                                  Subject actor, String reason, Ulid requestId, String requestFingerprint,
                                  PolicyRef policy, Ulid auditEventId, Instant occurredAt) {

    /** What happened to the task. */
    public enum Kind {
        OPENED, CLAIMED, ASSIGNED, REASSIGNED, DELEGATED, ESCALATED, APPROVED, REJECTED, CANCELLED, EXPIRED
    }

    @Override
    public String toString() {
        return "HumanTaskTransition[task=" + taskId.value() + ", version=" + version + ", kind=" + kind + "]";
    }
}
