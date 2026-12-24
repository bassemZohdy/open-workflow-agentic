package io.github.bassemzohdy.openworkflow.agentic.contracts.governance;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.Checks;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import java.util.Objects;

/**
 * Identity and exact content of a request to route or cancel a human task (WP-106). Like {@link HumanDecision} this is
 * data, not authorization: the service takes the actor from the verified caller, authorizes the change against the
 * retained task facts, and records it with its history row and audit event in one transaction.
 *
 * <p>Retries use the same id and the original expected version. Identical content returns the retained result; changed
 * content for a known id conflicts.
 *
 * @param id              the caller's id for this request
 * @param tenant          the tenant that owns the task
 * @param taskId          the human task
 * @param expectedVersion the task version the caller saw
 * @param actor           the person who asks for the change
 * @param kind            what to change
 * @param assignee        the person to give the task to, for the kinds that name one ({@link Kind#namesAssignee()}),
 *                        otherwise null
 * @param reason          the person's reason, or null. It is kept with the task's history only
 */
public record HumanTaskChange(Ulid id, String tenant, Ulid taskId, long expectedVersion, Subject actor, Kind kind,
                              Subject assignee, String reason) {

    public static final int MAX_REASON_LENGTH = 1_000;

    /** What a person can change about a task besides deciding it. */
    public enum Kind {
        /** Take an open task. */
        CLAIM(false),
        /** Give an open task to a person. */
        ASSIGN(true),
        /** Move a task from its assignee to another person. */
        REASSIGN(true),
        /** The assignee hands the task to another person. This moves an assignment; it grants no authority. */
        DELEGATE(true),
        /** Move the task to the next person on its approved escalation path. The caller does not choose who. */
        ESCALATE(false),
        /** Withdraw the task. */
        CANCEL(false);

        private final boolean namesAssignee;

        Kind(boolean namesAssignee) {
            this.namesAssignee = namesAssignee;
        }

        /** True when the request must say who gets the task. */
        public boolean namesAssignee() {
            return namesAssignee;
        }
    }

    public HumanTaskChange {
        Objects.requireNonNull(id, "id");
        tenant = Checks.requireText("tenant", tenant, 256);
        Objects.requireNonNull(taskId, "taskId");
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion must not be negative");
        }
        Objects.requireNonNull(actor, "actor");
        if (actor.kind() != SubjectKind.USER) {
            throw new IllegalArgumentException("a human task is changed by a user");
        }
        Objects.requireNonNull(kind, "kind");
        if (kind.namesAssignee() != (assignee != null)) {
            throw new IllegalArgumentException(kind + (kind.namesAssignee() ? " needs" : " does not take")
                    + " an assignee");
        }
        if (assignee != null && assignee.kind() != SubjectKind.USER) {
            throw new IllegalArgumentException("a human task is assigned to a user");
        }
        if (reason != null) {
            CanonicalEncoder.strictUtf8(Checks.requireNoNul("reason",
                    Checks.requireText("reason", reason, MAX_REASON_LENGTH)));
        }
        CanonicalEncoder.strictUtf8(tenant);
        CanonicalEncoder.strictUtf8(actor.id());
        if (assignee != null) {
            CanonicalEncoder.strictUtf8(Checks.requireNoNul("assignee", assignee.id()));
        }
    }

    /** The exact request identity. Do not treat this as authority, and do not log it: a reason can be private. */
    public String fingerprint() {
        return CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.human.task-change.v1")
                .text(id.value()).text(tenant).text(taskId.value()).number(expectedVersion)
                .text(actor.kind().name()).text(actor.id()).text(kind.name())
                .optionalText(assignee == null ? null : assignee.id()).optionalText(reason).toBytes());
    }

    @Override
    public String toString() {
        return "HumanTaskChange[id=" + id.value() + ", task=" + taskId.value() + ", kind=" + kind + "]";
    }
}
