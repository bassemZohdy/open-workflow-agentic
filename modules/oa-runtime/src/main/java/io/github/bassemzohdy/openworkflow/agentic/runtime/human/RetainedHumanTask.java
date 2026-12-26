package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.RiskTier;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A human task as stored, at one version (table {@code human.task}). It is the only producer of the
 * {@link HumanActionFacts} a policy decision is made from. Two equal values are the same task at the same version, which
 * is how a change made during a policy check is noticed.
 *
 * @param occurrence      digest of the listen occurrence that waits
 * @param agent           who acts for the initiator under the instance's grant, or null
 * @param riskPolicy      the approved policy that set the risk tier and the separation, not the one that decides actions
 * @param escalationPath  the approved people to escalate to, in order
 * @param escalationLevel how many entries of the path are used up
 * @param escalateAfter   how long somebody can have the task before the platform escalates it, or null if only people do
 * @param changedAt       when the task got to this version
 */
public record RetainedHumanTask(String tenant, Ulid id, Ulid instanceId, String waitKey, String occurrence, long version,
                                HumanTaskStatus status, String title, String instructions, Subject initiator,
                                Subject agent, Subject assignee, RiskTier riskTier,
                                HumanActionFacts.SeparationObligation separation, PolicyRef riskPolicy,
                                List<String> escalationPath, int escalationLevel, Duration escalateAfter,
                                Instant createdAt, Instant changedAt, Instant dueAt) {

    public RetainedHumanTask {
        Objects.requireNonNull(changedAt, "changedAt");
        Objects.requireNonNull(dueAt, "dueAt");
        escalationPath = List.copyOf(escalationPath);
    }

    /** The facts of this version. No agent task raises a human task yet, so that field stays empty. */
    public HumanActionFacts facts() {
        return new HumanActionFacts(tenant, id, version, status, dueAt, null, initiator, assignee, riskTier, separation);
    }

    /** True while someone can still act on the task. */
    public boolean active() {
        return status == HumanTaskStatus.OPEN || status == HumanTaskStatus.IN_PROGRESS;
    }

    /** This task as it opens when a person holds it from the start. */
    RetainedHumanTask heldBy(Subject person) {
        return new RetainedHumanTask(tenant, id, instanceId, waitKey, occurrence, version, HumanTaskStatus.IN_PROGRESS,
                title, instructions, initiator, agent, person, riskTier, separation, riskPolicy, escalationPath,
                escalationLevel, escalateAfter, createdAt, changedAt, dueAt);
    }

    /**
     * When the platform gives the task to the next person on the path, if nobody decides it or changes who has it before.
     * Null if that never happens: without a time for it, with nobody left on the path, or because the task is due earlier.
     */
    public Instant escalatesAt() {
        boolean nobodyLeft = escalationPath.stream().skip(escalationLevel).map(next -> new Subject(SubjectKind.USER, next))
                .allMatch(next -> next.equals(assignee) || separatedFrom(next));
        if (escalateAfter == null || !active() || nobodyLeft) {
            return null;
        }
        Instant at = changedAt.plus(escalateAfter);
        return at.isBefore(dueAt) ? at : null;
    }

    /** True when the approved risk policy keeps this person away from the task because they started the work. */
    boolean separatedFrom(Subject person) {
        return separation == HumanActionFacts.SeparationObligation.INITIATOR_MUST_NOT_ACT && initiator.equals(person);
    }

    /** Names no person and none of the task's text. */
    @Override
    public String toString() {
        return "RetainedHumanTask[id=" + id.value() + ", version=" + version + ", status=" + status + "]";
    }
}
