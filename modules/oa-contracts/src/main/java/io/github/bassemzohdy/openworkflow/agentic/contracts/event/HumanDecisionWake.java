package io.github.bassemzohdy.openworkflow.agentic.contracts.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import java.util.Objects;

/**
 * The event that tells a workflow about a human decision: which one, and whether it approves or rejects. It is always
 * the same for the same decision and wait. This is data, not proof that the decision is committed, audited, authorized,
 * or associated with the supplied wait. A producer must load and verify those retained facts; a consumer must also
 * evaluate the pinned SDK predicate and current ownership. Nothing here persists, matches, dispatches or releases a
 * workflow.
 */
public final class HumanDecisionWake {
    public static final String SOURCE = "urn:openworkflow:human-decision";
    public static final String TYPE = "io.openworkflow.human.decision.v1";
    private HumanDecisionWake() { }

    /** A task-specific route, so different human tasks do not share the same correlation route by default. */
    public static String route(Ulid taskId) { return "human:" + Objects.requireNonNull(taskId, "taskId").value(); }

    /** Who decided and what they wrote stay in governed storage. */
    public static InboxMessage message(HumanDecision decision, InboxWait wait) {
        Objects.requireNonNull(decision, "decision"); Objects.requireNonNull(wait, "wait");
        if (!decision.tenant().equals(wait.tenant()) || !route(decision.taskId()).equals(wait.route())
                || !TYPE.equals(wait.eventType())) throw new IllegalArgumentException("human decision and wait do not match");
        // ULIDs, the outcome's name and the lowercase hex digest are JSON-safe; no decision text is interpolated.
        String envelope = "{\"data\":{\"decisionId\":\"" + decision.id().value() + "\",\"outcome\":\""
                + decision.outcome().name() + "\",\"taskId\":\""
                + decision.taskId().value() + "\",\"waitDigest\":\"" + wait.digest()
                + "\"},\"datacontenttype\":\"application/json\",\"id\":\"" + decision.id().value()
                + "\",\"source\":\"" + SOURCE + "\",\"specversion\":\"1.0\",\"type\":\"" + TYPE + "\"}";
        return new InboxMessage(wait.tenant(), SOURCE, decision.id().value(), TYPE, wait.instanceId(), wait.route(), envelope);
    }

    /** Exact identity/content check in addition to the SDK predicate; equality alone is never delivery permission. */
    public static boolean matches(HumanDecision decision, InboxWait wait, InboxMessage candidate) {
        Objects.requireNonNull(candidate, "candidate");
        try { return message(decision, wait).equals(candidate); }
        catch (IllegalArgumentException mismatch) { return false; }
    }
}
