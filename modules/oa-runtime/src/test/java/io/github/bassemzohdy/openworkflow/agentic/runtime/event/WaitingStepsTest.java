package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Until when a step that waits can be woken, with the engine itself. */
class WaitingStepsTest extends GovernedListensFixture {

    /** Its own limit, or one of a step around it: whatever the engine reaches first, less the time for a checkpoint. */
    @ParameterizedTest
    @ValueSource(strings = {
            "- ask: { " + PERSON + ", timeout: { after: PT1M } }",
            "- ask: { " + PERSON + ", timeout: { after: { minutes: 1 } } }",
            "- ask: { " + PERSON + ", timeout: { after: '${ \"PT\" + \"1M\" }' } }",
            "- outer: { do: [ { ask: { " + PERSON + " } } ], timeout: { after: PT1M } }",
            "- outer: { do: [ { ask: { " + PERSON + ", timeout: { after: PT1H } } } ], timeout: { after: PT1M } }",
            "- outer: { do: [ { ask: { " + PERSON + ", timeout: { after: PT1M } } } ], timeout: { after: PT1H } }",
    })
    void theFirstTimeLimitCounts(String steps) throws Exception {
        WaitingStep step = waiting(people, steps);
        Duration remaining = step.remaining().orElseThrow();
        Duration most = Duration.ofMinutes(1).minus(COMMIT_TIMEOUT);
        assertTrue(remaining.compareTo(most) <= 0 && remaining.compareTo(most.minusSeconds(5)) > 0, remaining.toString());
        assertTrue(step.isCurrent());
        assertFalse(step.isTooLate());
    }

    /** The checkpoint has to commit in the first half of the time that is left for it, and to be over in the second one. */
    @Test
    void theCheckpointHasToBeOverBeforeTheTimeLimit() throws Exception {
        Duration rounding = Duration.ofMillis(5);
        Instant earliest = Instant.now().plusSeconds(60).minus(rounding);
        WaitingStep step = waiting(people, "- ask: { " + PERSON + ", timeout: { after: PT1M } }");
        InboxCheckpointMarker.TimeLimit limit = step.checkpointLimit().orElseThrow();
        assertTrue(limit.end().isAfter(earliest), limit.toString());
        assertTrue(limit.end().isBefore(Instant.now().plusSeconds(60).plus(rounding)), limit.toString());
        Duration half = Duration.between(limit.commitBy(), limit.end()).minus(COMMIT_TIMEOUT.dividedBy(2));
        assertTrue(half.abs().compareTo(rounding) < 0, limit.toString());
    }

    @Test
    void aStepWithoutATimeLimitCanAlwaysBeWoken() throws Exception {
        WaitingStep step = waiting(people, "- ask: { " + PERSON + " }");
        assertTrue(step.isCurrent());
        assertTrue(step.remaining().isEmpty() && step.checkpointLimit().isEmpty());
    }

    @Test
    void aLimitBeyondAllTimeIsAccepted() throws Exception {
        assertTrue(waiting(people, "- ask: { " + PERSON + ", timeout: { after: PT8760000H } }").isCurrent());
    }

    @Test
    void theTimeThatPassedBeforeTheStepBeganCountsToo() throws Exception {
        WaitingStep step = waiting(people, """
                - outer:
                    do:
                      - first: { wait: { milliseconds: 1000 } }
                      - ask: { %s }
                    timeout: { after: PT1M }
                """.formatted(PERSON));
        Duration most = Duration.ofMinutes(1).minus(COMMIT_TIMEOUT).minusSeconds(1);
        assertTrue(step.remaining().orElseThrow().compareTo(most) <= 0, step.remaining().toString());
    }

    /** The engine itself never tells that it left the step, and would record a late answer as well. */
    @Test
    void aStepCannotBeWokenShortlyBeforeItsTimeLimitAndLater() throws Exception {
        WaitingStep step = waiting(people, """
                - hurry:
                    try:
                      - ask: { %s, timeout: { after: { milliseconds: 1500 } } }
                    catch: { do: [ { nobody: { set: { answered: false } } } ] }
                - stay: { listen: { to: { one: { with: { type: other } } } } }
                """.formatted(PERSON));
        assertTrue(step.isCurrent());
        await(step::isTooLate);
        assertFalse(step.isCurrent());
        assertFalse(step.begin());
        assertEquals(WorkflowStatus.WAITING, step.workflow().instance().status());

        await(() -> step.remaining().orElseThrow().plus(COMMIT_TIMEOUT).plusMillis(300).isNegative());
        assertEquals(List.of(step), people.listening(), "until it is released");
        people.release(step);
        assertEquals(List.of(), people.listening());
    }

    /** Whoever releases the listens does it later, and the next question must not wait for that. */
    @Test
    void aStepAsksAgainWhileItsTimedOutListenIsStillHeld() throws Exception {
        instance("""
                - patient:
                    try:
                      - ask: { %s, timeout: { after: { milliseconds: 700 } } }
                    catch: { retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 1 } } } }
                """.formatted(PERSON)).start();
        await(() -> people.listening().stream().map(step -> step.task().iteration()).sorted().toList()
                .equals(List.of(1, 2)));
        for (WaitingStep step : people.listening()) {
            assertEquals(step.task().iteration() == 2, step.isCurrent());
        }
    }

    @Test
    void aLimitWithoutTimeForACheckpointLeavesNoTimeToAsk() throws Exception {
        WaitingStep step = waiting(people, "- ask: { " + PERSON + ", timeout: { after: { milliseconds: 400 } } }");
        assertTrue(step.isTooLate());
        assertFalse(step.isCurrent());
    }

    /** The engine does not register a run twice. If it did, one of the two would take the answer of the other. */
    @Test
    void aRunOfAStepWaitsOnlyOnce() throws Exception {
        WaitingStep step = waiting(people, "- ask: { " + PERSON + " }");
        TypeEventRegistration again = step.filters().getFirst();
        assertThrows(IllegalStateException.class, () -> people.register(again, 1));
        assertEquals(List.of(step), people.listening());

        assertTrue(step.begin());
        assertFalse(step.begin(), "somebody else is waking it");
        step.release();
        assertThrows(IllegalStateException.class, () -> people.register(again, 1), "the first one is being woken");
        step.end();
        people.register(again, 1);
        assertEquals(1, people.listening().size());
    }

    @Test
    void onlySoManyStepsWaitAtTheSameTime() throws Exception {
        String steps = "- ask: { " + PERSON + " }";
        CompletableFuture<WorkflowModel> first = instance(steps).start();
        CompletableFuture<WorkflowModel> second = instance(steps).start();
        await(() -> people.listening().size() == 2);
        assertInstanceOf(IllegalStateException.class, failure(instance(steps).start()));
        assertFalse(first.isDone() || second.isDone(), "the others go on waiting");

        answer(people.listening().getFirst(), 0, decision("REJECT"));
        CompletableFuture.anyOf(first, second).get(10, TimeUnit.SECONDS);
        instance(steps).start();
        await(() -> people.listening().size() == 2);
    }

    /** The engine ends the parallel steps of a cancelled workflow one after the other, and none may be woken meanwhile. */
    @Test
    void aCancelledWorkflowIsNotWokenAnyMore() throws Exception {
        WorkflowInstance instance = instance("""
                - both:
                    fork:
                      branches:
                        - other: { do: [ { hear: { listen: { to: { one: { with: { type: other } } } } } } ] }
                        - human: { do: [ { pause: { wait: { milliseconds: 200 } } }, { ask: { %s } } ] }
                """.formatted(PERSON));
        instance.start();
        await(() -> people.listening().size() == 1);
        WaitingStep step = people.listening().getFirst();
        List<Boolean> meanwhile = new CopyOnWriteArrayList<>();
        otherStepLeft = () -> {
            assertEquals(List.of(step), people.listening(), "the engine has not left this step yet");
            meanwhile.add(step.isCurrent());
        };
        instance.cancel();
        assertEquals(List.of(false), meanwhile);
        assertFalse(step.begin());
        assertEquals(List.of(), people.listening());
    }

    /** A loop comes to the same step again, and an answer to the first question is none to the second. */
    @Test
    void eachPassOfALoopWaitsForItself() throws Exception {
        CompletableFuture<WorkflowModel> done = instance("- each: { for: { each: item, in: '${ [1, 2] }' }, do: [ { ask: { "
                + PERSON + " } } ] }").start();
        await(() -> people.listening().size() == 1);
        WaitingStep first = people.listening().getFirst();
        answer(first, 0, decision("APPROVE"));
        await(() -> people.listening().size() == 1 && people.listening().getFirst() != first);
        WaitingStep second = people.listening().getFirst();
        assertFalse(first.isCurrent());
        assertTrue(second.isCurrent());
        assertEquals(1, first.task().iteration());
        assertEquals(2, second.task().iteration());
        people.release(first);
        assertTrue(second.isCurrent());
        answer(second, 0, decision("APPROVE"));
        done.get(10, TimeUnit.SECONDS);
    }

    @Test
    void nothingIsWokenAfterTheEnd() throws Exception {
        WaitingStep step = waiting(people, "- ask: { " + PERSON + " }");
        listens.close();
        assertTrue(transportClosed);
        assertFalse(step.isCurrent());
        assertFalse(step.begin());
        assertEquals(List.of(), people.listening());
        assertInstanceOf(IllegalStateException.class, failure(instance("- ask: { " + PERSON + " }").start()));
    }
}
