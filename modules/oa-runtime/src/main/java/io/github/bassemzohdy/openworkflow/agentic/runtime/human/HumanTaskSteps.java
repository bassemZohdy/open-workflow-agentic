package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.RiskTier;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.Checks;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTask;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskSettings.Rejection;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** The approved human steps. They and the other settings are checked once when the application starts. */
final class HumanTaskSteps {

    static final int MAX_STEPS = 256;
    static final int MAX_ESCALATIONS = 16;
    static final Duration MIN_TIME = Duration.ofSeconds(1);
    static final Duration MAX_TIME = Duration.ofDays(30);

    /** The workflow wait a step applies to. */
    private record Key(String tenant, String definition, String version, String position) {
    }

    /** {@code assignee} and {@code escalateAfter} can be null. */
    record Step(String title, String instructions, RiskTier riskTier, SeparationObligation separation, PolicyRef policy,
                Subject assignee, List<String> escalationPath, Duration escalateAfter, Duration dueIn,
                Rejection onRejection) {
    }

    private final Map<Key, Step> steps;

    private HumanTaskSteps(Map<Key, Step> steps) {
        this.steps = Map.copyOf(steps);
    }

    /** @throws IllegalArgumentException naming the step or the setting that cannot be used */
    static HumanTaskSteps of(HumanTaskSettings settings) {
        if (settings.steps().size() > MAX_STEPS) {
            throw new IllegalArgumentException("at most " + MAX_STEPS + " human steps can be configured");
        }
        if (settings.wakeInterval().compareTo(Duration.ofMillis(100)) < 0
                || settings.wakeInterval().compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("agentic.human.wake-interval must be from 100 milliseconds to 1 minute");
        }
        Map<Key, Step> steps = new HashMap<>();
        settings.steps().forEach((name, step) -> {
            try {
                Key key = new Key(Checks.requireText("tenant", step.tenant(), 256),
                        Checks.requireText("definition", step.definition(), 256),
                        Checks.requireText("definition-version", step.definitionVersion(), 64),
                        Checks.requireText("position", step.position(), 1024));
                if (steps.putIfAbsent(key, step(step)) != null) {
                    throw new IllegalArgumentException("another step applies to the same workflow wait");
                }
            } catch (IllegalArgumentException | NullPointerException invalid) {
                throw new IllegalArgumentException("agentic.human.steps." + name + ": " + invalid.getMessage(), invalid);
            }
        });
        return new HumanTaskSteps(steps);
    }

    private static Step step(HumanTaskSettings.Step step) {
        List<String> path = List.copyOf(step.escalationPath().orElse(List.of()));
        if (path.size() > MAX_ESCALATIONS || new HashSet<>(path).size() != path.size()) {
            throw new IllegalArgumentException("escalation-path has at most " + MAX_ESCALATIONS + " different people");
        }
        path.forEach(person -> new Subject(SubjectKind.USER, person));
        Duration dueIn = time("due-in", step.dueIn());
        Duration escalateAfter = step.escalateAfter().map(after -> time("escalate-after", after)).orElse(null);
        if (escalateAfter != null && (path.isEmpty() || escalateAfter.compareTo(dueIn) >= 0)) {
            throw new IllegalArgumentException("escalate-after needs an escalation-path, and must be shorter than due-in");
        }
        return new Step(Checks.requireText("title", step.title(), HumanTask.MAX_TITLE_LENGTH),
                Checks.requireText("instructions", step.instructions(), HumanTask.MAX_INSTRUCTIONS_LENGTH),
                Objects.requireNonNull(step.riskTier(), "risk-tier"),
                Objects.requireNonNull(step.separation(), "separation"),
                new PolicyRef(step.policyId(), step.policyVersion()),
                step.assignee().map(person -> new Subject(SubjectKind.USER, person)).orElse(null), path, escalateAfter,
                dueIn, Objects.requireNonNull(step.onRejection(), "on-rejection"));
    }

    private static Duration time(String name, Duration time) {
        if (Objects.requireNonNull(time, name).compareTo(MIN_TIME) < 0 || time.compareTo(MAX_TIME) > 0) {
            throw new IllegalArgumentException(name + " must be from 1 second to " + MAX_TIME.toDays() + " days");
        }
        return time.truncatedTo(ChronoUnit.MILLIS);
    }

    /** The step approved for this wait of this tenant, or empty: then nobody may be asked. */
    Optional<Step> find(InboxWait wait) {
        return Optional.ofNullable(steps.get(new Key(wait.tenant(), wait.namespace() + "/" + wait.definition(),
                wait.version(), wait.taskPosition())));
    }
}
