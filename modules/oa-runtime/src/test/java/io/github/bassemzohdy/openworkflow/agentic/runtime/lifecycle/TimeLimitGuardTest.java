package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.EngineRecords;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.RecordedTries;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.TimeLimits;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowError;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.lifecycle.TaskCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskRetriedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionCompletableListener;
import java.lang.ref.WeakReference;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The guard with the real engine. A step whose name begins with "slow" takes as long as the test wants, so its group is out
 * of time before the step ends, however busy the machine is. One whose name begins with "stored" ends at once, but then it
 * takes as long as the test wants to record it.
 */
@Timeout(60)
class TimeLimitGuardTest {

    /** The steps that other listeners heard of. The second run of "a" is "a 2". */
    private final List<String> began = new CopyOnWriteArrayList<>();
    private final List<String> ended = new CopyOnWriteArrayList<>();
    /** What the guard held: "a" is the start of a step, "a ends" its end. */
    private final List<String> held = new CopyOnWriteArrayList<>();
    private final Map<String, CompletableFuture<Void>> slow = new ConcurrentHashMap<>();
    private volatile WeakReference<Object> group;
    private WorkflowApplication application;
    private CompletableFuture<WorkflowModel> result;

    private final class Recorded extends TimeLimitGuard {
        @Override
        public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
            return note(super.onTaskStarted(event), event.taskContext().taskName());
        }

        @Override
        public CompletableFuture<?> onTaskRetried(TaskRetriedEvent event) {
            return note(super.onTaskRetried(event), event.taskContext().taskName());
        }

        @Override
        public CompletableFuture<?> onTaskCompleted(TaskCompletedEvent event) {
            return note(super.onTaskCompleted(event), event.taskContext().taskName() + " ends");
        }

        private CompletableFuture<?> note(CompletableFuture<?> answer, String event) {
            if (!answer.isDone()) {
                held.add(event);
            }
            return answer;
        }
    }

    /** Any other listener. The engine goes on after it has answered. */
    private final class Other implements WorkflowExecutionCompletableListener {
        @Override
        public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
            return begin(event.taskContext());
        }

        @Override
        public CompletableFuture<?> onTaskRetried(TaskRetriedEvent event) {
            return begin(event.taskContext());
        }

        @Override
        public CompletableFuture<?> onTaskCompleted(TaskCompletedEvent event) {
            String name = event.taskContext().taskName();
            ended.add(name);
            if (name.equals("kept")) {
                sleep(300);
            }
            return name.startsWith("stored") ? slow.computeIfAbsent(name, key -> new CompletableFuture<>())
                    : CompletableFuture.completedFuture(null);
        }

        private synchronized CompletableFuture<?> begin(TaskContextData step) {
            String name = step.taskName();
            for (int run = 2; began.contains(name); run++) {
                name = step.taskName() + " " + run;
            }
            if (name.equals("group")) {
                group = new WeakReference<>(step);
            }
            var end = name.startsWith("slow") ? slow.computeIfAbsent(name, key -> new CompletableFuture<>())
                    : CompletableFuture.completedFuture(null);
            began.add(name);
            if (name.equals("busy")) {
                sleep(300);
            }
            return end;
        }
    }

    private static final class NoRecords implements EngineRecords {
        @Override
        public CompletableFuture<Void> failureHandled(WorkflowContextData workflow, TaskContextData attempted, int attempt,
                WorkflowError error, Instant nextAttempt) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Instant> pauseBegins(WorkflowContextData workflow, TaskContextData pause, Instant end) {
            return CompletableFuture.completedFuture(end);
        }

        @Override
        public CompletableFuture<Void> timeLimitBegins(WorkflowContextData workflow, TaskContextData step, TimeLimits.Kind kind,
                Instant end) {
            return CompletableFuture.completedFuture(null);
        }
    }

    private void start(String steps) {
        application = RecordedTries.applyTo(WorkflowApplication.builder(), new NoRecords()).disableLifeCycleCEPublishing()
                .disableStatusChangePublishing().withListener(new Other()).withListener(new Recorded()).build();
        try {
            result = application.workflowDefinition(WorkflowReader.readWorkflowFromString("""
                    document: { dsl: '1.0.0', namespace: test, name: limits, version: '1.0.0' }
                    use:
                      timeouts: { short: { after: { milliseconds: 100 } } }
                      retries: { short: { limit: { duration: { milliseconds: 100 } } } }
                    do:
                    """ + steps.indent(2), WorkflowFormat.YAML)).instance(Map.of("limit", "PT0.1S")).start();
        } catch (java.io.IOException impossible) {
            throw new java.io.UncheckedIOException(impossible);
        }
    }

    @AfterEach
    void close() {
        application.close();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private static void until(BooleanSupplier condition, String what) {
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20); !condition.getAsBoolean(); sleep(5)) {
            assertTrue(System.nanoTime() < end, "timed out: " + what);
        }
    }

    private void untilBegan(String step) {
        until(() -> began.contains(step), step + " begins; so far " + began);
    }

    private void end(String step) {
        slow.computeIfAbsent(step, key -> new CompletableFuture<>()).complete(null);
    }

    /**
     * Ends a step that is out of time, or whose group is, and expects that only this is held. The workflow must still run
     * then: the engine starts nothing in one that has ended.
     */
    private void assertHeldAfter(String step, String... events) {
        assertFalse(result.isDone(), "the workflow has ended");
        List<String> before = List.copyOf(began);
        List<String> recorded = List.copyOf(ended);
        end(step);
        until(() -> held.size() >= events.length, "nothing holds " + List.of(events) + "; began: " + began + "; ended: " + ended);
        assertEquals(List.of(events), held);
        assertEquals(before, began, "no other listener hears of a step that does not start");
        assertEquals(recorded, ended, "no other listener hears of the end of a step that is too late");
    }

    private void endWorkflow() throws Exception {
        end("slowLast");
        assertEquals(Map.of("ended", true), result.get(20, TimeUnit.SECONDS).asMap().orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{ do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], timeout: { after: { milliseconds: 100 } } }",
            "{ do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], timeout: short }",
            "{ do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], timeout: { after: '${ .limit }' } }",
            // The limit is that of a step further out.
            "{ do: [ inner: { do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ] } ], timeout: short }",
            "{ for: { each: n, in: '[1]' }, do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], timeout: short }",
            "{ try: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], catch: { do: [ never: { set: { n: 3 } } ] }, timeout: short }",
            // The shorter one of two limits counts.
            "{ try: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], "
                    + "catch: { retry: { limit: { duration: { seconds: 60 } } } }, timeout: short }",
            "{ try: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], catch: { retry: short }, timeout: { after: { seconds: 60 } } }",
            // The limit for all attempts of a try, and for its catch.
            "{ try: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], catch: { retry: short } }",
            "{ try: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], "
                    + "catch: { retry: { limit: { duration: { milliseconds: 100 }, attempt: { duration: { seconds: 60 } } } } } }",
            "{ try: [ fails: { raise: { error: { type: 'https://example.com/errors/broken', status: 500 } } } ], "
                    + "catch: { do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], retry: short } }"})
    void noStepOfAGroupCountsOrStartsAfterItsTime(String group) throws Exception {
        assertHeldInGroup(group, "slow", "slow ends");
        close();
        began.clear();
        held.clear();
        slow.clear();
        assertHeldInGroup(group.replace("slow:", "stored:"), "stored", "next");
    }

    private void assertHeldInGroup(String group, String step, String event) throws Exception {
        start("""
                - hurry:
                    try: [ group: %s ]
                    catch: { do: [ instead: { set: { late: true } } ] }
                - slowLast: { set: { ended: true } }
                """.formatted(group));
        untilBegan("slowLast");
        assertTrue(began.containsAll(List.of(step, "instead")), began.toString());
        assertEquals(List.of(), held);
        assertHeldAfter(step, event);
        endWorkflow();
    }

    @ParameterizedTest
    @CsvSource({"slow, slow ends", "stored, stored"})
    void noRoundOfALoopCountsOrStartsAfterItsTime(String step, String event) throws Exception {
        assertHeldInGroup("{ for: { each: n, in: '[1, 2]' }, do: [ %s: { set: { n: 1 } } ], timeout: short }".formatted(step),
                step, event);
    }

    /** Here the step itself has a limit, and the group has none. */
    @Test
    void aStepDoesNotCountAfterItsOwnTime() throws Exception {
        assertHeldInGroup("{ do: [ slow: { set: { n: 1 }, timeout: short }, next: { set: { n: 2 } } ] }", "slow", "slow ends");
    }

    @Test
    void noBranchGoesOnAfterTheTimeOfItsGroup() throws Exception {
        start("""
                - hurry:
                    try:
                      - group:
                          fork:
                            branches:
                              - one: { do: [ slow1: { set: { n: 1 } }, next1: { set: { n: 2 } } ] }
                              - two: { do: [ slow2: { set: { n: 1 } }, next2: { set: { n: 2 } } ] }
                          timeout: short
                    catch: { do: [ instead: { set: { late: true } } ] }
                - slowLast: { set: { ended: true } }
                """);
        untilBegan("slowLast");
        assertHeldAfter("slow1", "slow1 ends");
        assertHeldAfter("slow2", "slow1 ends", "slow2 ends");
        endWorkflow();
    }

    /** The attempt that was given up and the next one can run at the same time. */
    @Test
    void noStepOfAnAttemptCountsAfterItsTime() throws Exception {
        end("slow 2");
        start("""
                - hurry:
                    try: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ]
                    catch: { retry: { limit: { attempt: { count: 3, duration: { seconds: 1 } } } } }
                - slowLast: { set: { ended: true } }
                """);
        untilBegan("slowLast");
        assertEquals(List.of("hurry", "slow", "slow 2", "next", "slowLast"), began);
        assertHeldAfter("slow", "slow ends");
        endWorkflow();
    }

    @Test
    void theStepsOfTheCatchDoNotCountTowardsTheTimeOfAnAttempt() throws Exception {
        end("slow 2");
        start("""
                - hurry:
                    try: [ fails: { raise: { error: { type: 'https://example.com/errors/broken', status: 500 } } } ]
                    catch:
                      do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ]
                      retry: { limit: { attempt: { count: 1, duration: { milliseconds: 100 } } } }
                      then: continue
                """);
        untilBegan("slow");
        sleep(200);
        end("slow");
        result.get(20, TimeUnit.SECONDS);
        assertEquals(List.of("hurry", "fails", "slow", "next", "fails 2", "slow 2", "next 2"), began);
        assertEquals(List.of(), held);
    }

    @Test
    void everyRunOfAGroupHasItsOwnTime() throws Exception {
        end("slow 2");
        start("""
                - rounds:
                    for: { each: n, in: '[1, 2]' }
                    do:
                      - hurry:
                          try: [ group: { do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], timeout: { after: { seconds: 1 } } } ]
                          catch: { do: [ instead: { set: { late: true } } ] }
                - slowLast: { set: { ended: true } }
                """);
        untilBegan("slowLast");
        assertEquals(List.of("rounds", "hurry", "group", "slow", "instead", "hurry 2", "group 2", "slow 2", "next", "slowLast"),
                began);
        assertHeldAfter("slow", "slow ends");
        endWorkflow();
    }

    /** The engine starts its timer only when it has its thread back. Without the guard this group would not run out of time. */
    @Test
    void aGroupThatKeepsTheThreadOfTheEngineIsOutOfTimeToo() throws Exception {
        start("""
                - hurry:
                    try: [ group: { do: [ busy: { set: { n: 1 } }, next: { set: { n: 2 } } ], timeout: short } ]
                    catch: { do: [ instead: { set: { late: true } } ] }
                """);
        result.get(20, TimeUnit.SECONDS);
        assertEquals(List.of("hurry", "group", "busy", "instead"), began);
        assertEquals(List.of("busy ends"), held);
    }

    /** The timer of the engine for these limits ends with the last step inside the try. So nothing would end a try that is held. */
    @ParameterizedTest
    @ValueSource(strings = {"duration: { milliseconds: 100 }", "attempt: { duration: { milliseconds: 100 } }"})
    void aTryIsNotHeldIfTheTimeOfItsAttemptsEndsAfterItsLastStep(String limit) throws Exception {
        start("- hurry: { try: [ kept: { set: { ended: true } } ], catch: { retry: { limit: { %s } } } }".formatted(limit));
        assertEquals(Map.of("ended", true), result.get(20, TimeUnit.SECONDS).asMap().orElseThrow());
        assertEquals(List.of(), held);
    }

    /** For the engine, the limits of a retry are none if they are zero. A million days are too many for a clock of nanoseconds. */
    @ParameterizedTest
    @ValueSource(strings = {"seconds: 0", "days: 1000000"})
    void withoutALimitOrWithinItNothingIsHeld(String limit) throws Exception {
        start("""
                - hurry:
                    try: [ slow: { set: { n: 1 }, timeout: { after: { seconds: 30 } } }, next: { set: { n: 2 } } ]
                    catch: { retry: { limit: { duration: { %1$s }, attempt: { count: 1, duration: { %1$s } } } } }
                - group: { do: [ last: { set: { ended: true } } ] }
                """.formatted(limit));
        untilBegan("slow");
        sleep(50);
        end("slow");
        result.get(20, TimeUnit.SECONDS);
        assertEquals(List.of("hurry", "slow", "next", "group", "last"), began);
        assertEquals(List.of(), held);
    }

    /** The guard lives as long as the application. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{ do: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], timeout: short }",
            "{ try: [ slow: { set: { n: 1 } }, next: { set: { n: 2 } } ], "
                    + "catch: { retry: { limit: { attempt: { count: 0, duration: { milliseconds: 100 } } } } } }"})
    void itForgetsAGroupThatHasEnded(String definition) throws Exception {
        start("""
                - hurry:
                    try: [ group: %s ]
                    catch: { do: [ instead: { set: { late: true } } ] }
                - slowLast: { set: { ended: true } }
                """.formatted(definition));
        untilBegan("slowLast");
        assertHeldAfter("slow", "slow ends");
        endWorkflow();
        until(() -> {
            System.gc();
            return group.get() == null;
        }, "the context of the group is still in memory");
    }
}
