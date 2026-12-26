package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.RiskTier;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Settings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** A human step that cannot be used is found when the application starts, not when a workflow needs a person. */
class HumanTaskStepsTest {

    private static final Step GOOD = Step.approved();

    private static Step step(String tenant, String position, String title, String instructions, RiskTier risk,
                             String policy, String assignee) {
        return new Step(tenant, "agentic/human-test", "1", position, title, instructions, risk,
                SeparationObligation.INITIATOR_MUST_NOT_ACT, policy, "7", Optional.ofNullable(assignee), Optional.empty(),
                Optional.empty(), Duration.ofHours(1), HumanTaskSettings.Rejection.STOP);
    }

    private static String refusal(Step step) {
        String message = assertThrows(IllegalArgumentException.class, () -> HumanTaskSteps.of(Settings.of(step)))
                .getMessage();
        assertTrue(message.startsWith("agentic.human.steps.step-0: "), message);
        return message;
    }

    @Test
    void aStepWithinTheLimitsIsAccepted() {
        assertDoesNotThrow(() -> HumanTaskSteps.of(Settings.of()));
        assertDoesNotThrow(() -> HumanTaskSteps.of(Settings.of(GOOD.dueIn(Duration.ofSeconds(1)).escalatingTo(
                IntStream.range(0, 16).mapToObj(i -> "person-" + i).toArray(String[]::new)))));
        assertDoesNotThrow(() -> HumanTaskSteps.of(Settings.of(GOOD.dueIn(Duration.ofDays(30)))));
        assertDoesNotThrow(() -> HumanTaskSteps.of(Settings.of(GOOD.escalatingTo("bob")
                .escalatingAfter(Duration.ofSeconds(1)).dueIn(Duration.ofMillis(1_001)))));
    }

    @Test
    void aStepThatCannotBeUsedIsRefusedByName() {
        for (Step bad : List.of(
                step(" ", "do/0", "t", "i", RiskTier.LOW, "p", null),
                step("tenant", "", "t", "i", RiskTier.LOW, "p", null),
                step("tenant", "do/0", " ", "i", RiskTier.LOW, "p", null),
                step("tenant", "do/0", "x".repeat(201), "i", RiskTier.LOW, "p", null),
                step("tenant", "do/0", "t", "x".repeat(4_001), RiskTier.LOW, "p", null),
                step("tenant", "do/0", "t", "i", null, "p", null),
                step("tenant", "do/0", "t", "i", RiskTier.LOW, " ", null),
                step("tenant", "do/0", "t", "i", RiskTier.LOW, "p", " "),
                GOOD.separated(null),
                GOOD.dueIn(null),
                GOOD.dueIn(Duration.ofMillis(999)),
                GOOD.dueIn(Duration.ofDays(30).plusSeconds(1)),
                GOOD.onRejection(null),
                GOOD.escalatingTo("alice", " "),
                GOOD.escalatingTo("alice", "bob", "alice"),
                GOOD.escalatingTo(IntStream.range(0, 17).mapToObj(i -> "person-" + i).toArray(String[]::new)))) {
            refusal(bad);
        }
        assertTrue(refusal(GOOD.dueIn(Duration.ZERO)).contains("due-in"));
        Step escalating = GOOD.escalatingTo("bob");
        for (Step bad : List.of(
                GOOD.escalatingAfter(Duration.ofMinutes(1)),
                GOOD.escalatingTo().escalatingAfter(Duration.ofMinutes(1)),
                escalating.escalatingAfter(Duration.ofMillis(999)),
                escalating.escalatingAfter(Duration.ofDays(30).plusSeconds(1)).dueIn(Duration.ofDays(30)),
                escalating.escalatingAfter(Duration.ofHours(1)))) {
            assertTrue(refusal(bad).contains("escalate-after"));
        }
    }

    @Test
    void aWorkflowWaitHasOneStep() {
        Map<String, HumanTaskSettings.Step> steps = new LinkedHashMap<>();
        steps.put("first", GOOD);
        steps.put("second", GOOD.separated(SeparationObligation.NONE));
        String message = assertThrows(IllegalArgumentException.class, () -> HumanTaskSteps.of(
                new Settings(steps, Duration.ofSeconds(2)))).getMessage();
        assertTrue(message.endsWith("another step applies to the same workflow wait"), message);
    }

    @Test
    void theWakeIntervalIsBounded() {
        for (Duration good : List.of(Duration.ofMillis(100), Duration.ofMinutes(1))) {
            assertDoesNotThrow(() -> HumanTaskSteps.of(new Settings(Map.of(), good)));
        }
        for (Duration bad : List.of(Duration.ofSeconds(-1), Duration.ZERO, Duration.ofMillis(99), Duration.ofSeconds(61))) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> HumanTaskSteps.of(new Settings(Map.of(), bad)))
                    .getMessage().startsWith("agentic.human.wake-interval"));
        }
    }

    @Test
    void theNumberOfStepsIsBounded() {
        Step[] steps = IntStream.range(0, 257).mapToObj(i -> step("tenant", "do/" + i, "t", "i", RiskTier.LOW, "p", null))
                .toArray(Step[]::new);
        assertEquals("at most 256 human steps can be configured", assertThrows(IllegalArgumentException.class,
                () -> HumanTaskSteps.of(Settings.of(steps))).getMessage());
        assertDoesNotThrow(() -> HumanTaskSteps.of(Settings.of(java.util.Arrays.copyOf(steps, 256))));
    }
}
