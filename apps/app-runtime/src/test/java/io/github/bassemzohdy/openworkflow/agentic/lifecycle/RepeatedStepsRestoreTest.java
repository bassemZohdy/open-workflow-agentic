package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.TimeLimitGuard;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CheckpointingWriter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.EngineStateWriter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.EngineRecords;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.RecordedTries;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.TimeLimits;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.UnrestorableStepsException;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceReader;
import io.quarkus.test.junit.QuarkusTest;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.api.types.Workflow;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionCompletableListener;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceWriter;
import io.serverlessworkflow.impl.persistence.WorkflowPersistenceListener;
import jakarta.inject.Inject;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Restores a workflow from the application's own PostgreSQL records after a crash at every checkpoint. The workflow has
 * two rounds, each with a failed and a retried step, a loop, a called function and parallel branches. StepHistoryTest has
 * the single cases.
 */
@QuarkusTest
class RepeatedStepsRestoreTest {
    private static final String PATH = "poroa12sl";
    /** So many checkpoints lead into the second round. */
    private static final int IN_THE_SECOND_ROUND = 34;

    private static final Set<String> CHECKPOINTS = Set.of("taskRetried", "taskCompleted", "failureHandled");

    @Inject EngineStateWriter writer;
    @Inject JpaInstanceReader reader;
    @Inject DataSource data;

    /** One process: a workflow application whose writer stops answering at one of its checkpoints. */
    private final class Process implements AutoCloseable {
        final CompletableFuture<Void> crashed = new CompletableFuture<>();
        final AtomicInteger checkpoints = new AtomicInteger();
        /** What the process has begun to write. Another branch can still be writing at the crash. */
        final List<CompletableFuture<Void>> writing = new ArrayList<>();
        final PersistenceCommitGate gate = new PersistenceCommitGate(Duration.ofSeconds(20), Clock.systemUTC());
        final WorkflowApplication application;
        final WorkflowDefinition definition;

        Process(String id, int crashAfter) throws Exception {
            this(id, WorkflowReader.readWorkflowFromClasspath("lifecycle/repeated-steps.yaml"), crashAfter, null, true);
        }

        /**
         * @param crashAt the step whose checkpoint is not answered any more, or null
         * @param guarded whether the process itself notices that a step is too late
         */
        Process(String id, Workflow workflow, int crashAfter, String crashAt, boolean guarded) {
            var crashing = (PersistenceInstanceWriter) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {PersistenceInstanceWriter.class, EngineRecords.class}, (proxy, method, arguments) -> {
                        switch (method.getName()) {
                            case "completed": // The records stay, so that the test can compare them.
                                return CompletableFuture.completedFuture(null);
                            case "close":
                                return null;
                            default:
                        }
                        var written = new CompletableFuture<Void>();
                        synchronized (writing) {
                            if (CHECKPOINTS.contains(method.getName()) && (checkpoints.incrementAndGet() > crashAfter
                                    || ((TaskContextData) arguments[1]).taskName().equals(crashAt))) {
                                crashed.complete(null);
                                return new CompletableFuture<>();
                            }
                            writing.add(written);
                        }
                        return ((CompletableFuture<?>) method.invoke(writer, arguments))
                                .whenComplete((done, failure) -> written.complete(null));
                    });
            var records = new CheckpointingWriter(crashing, gate, (operation, checkpoint) -> { });
            var builder = RecordedTries.applyTo(WorkflowApplication.builder(), records).withId(id).disableLifeCycleCEPublishing()
                    .disableStatusChangePublishing().withListener(new WorkflowPersistenceListener(records))
                    .withListener(new LimitsAtTheStart());
            application = (guarded ? builder.withListener(new TimeLimitGuard()) : builder).build();
            definition = application.workflowDefinition(workflow);
        }

        /** Runs until the crash, or until the end. */
        String run(WorkflowInstance instance) throws Exception {
            var result = instance.start();
            CompletableFuture.anyOf(result, crashed).get(20, TimeUnit.SECONDS);
            finishWriting();
            assertTrue(gate.status().healthy(), () -> gate.status().toString());
            return crashed.isDone() ? null : (String) result.join().asMap().orElseThrow().get("path");
        }

        /** The application takes the lock of a workflow before it restores it. This test does not, so it waits here. */
        private void finishWriting() {
            CompletableFuture<?>[] begun;
            synchronized (writing) {
                begun = writing.toArray(CompletableFuture[]::new);
            }
            CompletableFuture.allOf(begun).orTimeout(20, TimeUnit.SECONDS).join();
        }

        @Override
        public void close() {
            finishWriting();
            application.close();
            gate.close();
        }
    }

    /** How much time the step "hold", or the step around it, has left when "hold" begins. */
    private final Map<String, Duration> left = new ConcurrentHashMap<>();

    private final class LimitsAtTheStart implements WorkflowExecutionCompletableListener {
        @Override
        public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
            if (event.taskContext().taskName().equals("hold")) {
                for (var step = (TaskContext) event.taskContext(); step != null; step = step.parent().orElse(null)) {
                    TimeLimits.ofStep((WorkflowContext) event.workflowContext(), step).or(orOfAllAttempts(step))
                            .ifPresent(end -> left.put(event.workflowContext().instanceData().id(), end.left()));
                }
            }
            return CompletableFuture.completedFuture(null);
        }

        private Supplier<Optional<TimeLimits.End>> orOfAllAttempts(TaskContext step) {
            return () -> TimeLimits.ofRetry(step);
        }
    }

    private Duration left(String workflow) throws InterruptedException {
        for (long end = System.nanoTime() + 10_000_000_000L; !left.containsKey(workflow); Thread.sleep(10)) {
            assertTrue(System.nanoTime() < end, "the step did not begin");
        }
        return left.remove(workflow);
    }

    private static void assertBetween(Duration least, Duration most, Duration actual) {
        assertTrue(actual.compareTo(least) >= 0 && actual.compareTo(most) <= 0, () -> least + " <= " + actual + " <= " + most);
    }

    private static String newApplication() {
        return "repeated-" + UUID.randomUUID();
    }

    /** Starts a workflow and crashes. Returns its id. The clock of the computer that restores it is an hour behind. */
    private String crashed(String application, int checkpoints) throws Exception {
        try (var process = new Process(application, checkpoints)) {
            var instance = process.definition.instance(Map.of());
            assertEquals(null, process.run(instance));
            update("update taskinfoentity set instant = instant + interval '1 hour' where workflowinstanceid = ?",
                    instance.id());
            return instance.id();
        }
    }

    private List<String> completed(String workflow) throws SQLException {
        List<String> steps = new ArrayList<>();
        try (var c = data.getConnection(); var q = c.prepareStatement(
                "select jsonpointer from taskinfoentity where workflowinstanceid = ? and task_type = 1 order by jsonpointer")) {
            q.setString(1, workflow);
            try (var r = q.executeQuery()) {
                while (r.next()) {
                    steps.add(r.getString(1));
                }
            }
        }
        return steps;
    }

    private int update(String sql, String... values) throws SQLException {
        try (var c = data.getConnection(); var q = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                q.setString(i + 1, values[i]);
            }
            return q.executeUpdate();
        }
    }

    @Test
    void aCrashAtAnyCheckpointRepeatsNoCompletedStepAndLosesNone() throws Exception {
        int checkpoints;
        List<String> expected;
        try (var undisturbed = new Process(newApplication(), Integer.MAX_VALUE)) {
            var instance = undisturbed.definition.instance(Map.of());
            assertEquals(PATH + PATH, undisturbed.run(instance));
            checkpoints = undisturbed.checkpoints.get();
            expected = completed(instance.id());
        }
        assertTrue(checkpoints > IN_THE_SECOND_ROUND, "checkpoints: " + checkpoints);
        for (int first = 0; first < checkpoints; first++) {
            String application = newApplication();
            String workflow = crashed(application, first);
            String path = null;
            for (int next : new int[] {2, Integer.MAX_VALUE}) { // A second crash soon after the first one.
                try (var process = new Process(application, next)) {
                    path = process.run(reader.find(process.definition, workflow).orElseThrow());
                }
                if (path != null) {
                    break;
                }
            }
            assertEquals(PATH + PATH, path, "crashed after " + first + " checkpoints");
            assertEquals(expected, completed(workflow), "crashed after " + first + " checkpoints");
        }
    }

    /** When the step ends, the workflow is already in the catch. After a restart it goes on there, and not behind the step. */
    @ParameterizedTest
    @ValueSource(strings = {
            "slow: { wait: { milliseconds: 300 }, timeout: { after: { milliseconds: 100 } } }",
            "group: { do: [ slow: { wait: { milliseconds: 300 } } ], timeout: { after: { milliseconds: 100 } } }"})
    void aStepThatEndsAfterItsTimeLimitDoesNotCount(String step) throws Exception {
        aStepThatEndsAfterItsTimeLimitDoesNotCount(step, true);
    }

    /** The time limit can pass while the step is being recorded. Then only the database can tell which one came first. */
    @Test
    void aStepOfAnAttemptThatHasFailedIsNotRecorded() throws Exception {
        aStepThatEndsAfterItsTimeLimitDoesNotCount(
                "slow: { wait: { milliseconds: 300 }, timeout: { after: { milliseconds: 100 } } }", false);
    }

    private void aStepThatEndsAfterItsTimeLimitDoesNotCount(String step, boolean guarded) throws Exception {
        Workflow workflow = WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: agentic-test, name: too-late, version: '1.0.0' }
                do:
                  - ask:
                      try: [ %s ]
                      catch:
                        do:
                          - instead: { set: { path: i } }
                          - pause: { wait: { milliseconds: 600 } }
                          - more: { set: { path: '${ .path + "m" }' } }
                  - last: { set: { path: '${ .path + "l" }' } }
                """.formatted(step), WorkflowFormat.YAML);
        String application = newApplication();
        String id;
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, "pause", guarded)) {
            var instance = process.definition.instance(Map.of());
            assertEquals(null, process.run(instance));
            assertEquals(guarded ? 0 : 1, process.gate.status().heldCalls());
            id = instance.id();
        }
        assertEquals(List.of("do/0/ask/catch/do/0/instead"), completed(id));
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, guarded)) {
            assertEquals("iml", process.run(reader.find(process.definition, id).orElseThrow()));
        }
    }

    /** The failure is not tried again after the restart: "more" finds the same error, although it is no text that PostgreSQL stores. */
    @Test
    void theErrorIsTheSameAfterARestart() throws Exception {
        Workflow workflow = WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: agentic-test, name: caught, version: '1.0.0' }
                do:
                  - ask:
                      try: [ fail: { raise: { error: { type: 'https://example.com/test', status: 503, detail: "\\0\\u00e9\\ud83d'" } } } ]
                      catch:
                        do:
                          - note: { set: { path: '${ $error.status | tostring }' } }
                          - more: { set: { path: '${ .path + $error.type + $error.detail + $error.instance }' } }
                """, WorkflowFormat.YAML);
        for (int crash = 1; crash <= 2; crash++) { // After the failure is recorded, and after the first step.
            String application = newApplication();
            String id;
            try (var process = new Process(application, workflow, crash, null, true)) {
                var instance = process.definition.instance(Map.of());
                assertEquals(null, process.run(instance));
                id = instance.id();
            }
            try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
                assertEquals("503https://example.com/test\0\u00e9\ud83d'do/0/ask/try/0/fail",
                        process.run(reader.find(process.definition, id).orElseThrow()));
            }
            assertEquals(1, update("update task.handled_failure set attempt = attempt where workflow_id = ?", id));
        }
    }

    /** Otherwise the delay would begin again after a restart. */
    @Test
    void theTimeOfTheNextAttemptIsRecordedBeforeTheDelay() throws Exception {
        Workflow workflow = WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: agentic-test, name: delayed, version: '1.0.0' }
                do:
                  - ask:
                      try: [ fail: { raise: { error: { type: 'https://example.com/test', status: 503 } } } ]
                      catch: { retry: { delay: { milliseconds: 100 }, limit: { attempt: { count: 1 } } } }
                """, WorkflowFormat.YAML);
        try (var process = new Process(newApplication(), workflow, 2, null, true)) {
            var instance = process.definition.instance(Map.of());
            assertEquals(null, process.run(instance));
            assertEquals(1, update("update task.handled_failure set attempt = attempt where workflow_id = ? and attempt = 0 "
                    + "and next_attempt_at is not null", instance.id()));
        }
    }

    /**
     * Each pause takes an hour, and the hour passes while no process runs. The next process does not begin it again, but the
     * next run of the same step takes its full time.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "- each: { for: { each: item, in: '${ [1, 2] }' }, do: [ pause: { wait: PT1H }, note: { set: { path: '${ .path + \"n\" }' } } ] }",
            """
              - pause: { wait: PT1H }
                - note: { set: { path: '${ .path + "n" }' } }
                - decide: { switch: [ again: { when: '${ .path == "n" }', then: pause }, done: { then: end } ] }""",
            "- both: { fork: { branches: [ one: { do: [ pause: { wait: PT1H }, again: { wait: PT1H } ] }, two: { set: { a: 1 } } ] } }\n"
                    + "  - note: { set: { path: nn } }"})
    void aPauseGoesOnAfterARestart(String steps) throws Exception {
        Workflow workflow = WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: agentic-test, name: pausing, version: '1.0.0' }
                do:
                  %s
                """.formatted(steps.strip().replaceAll("\n +", "\n  ")), WorkflowFormat.YAML);
        String application = newApplication();
        String id = null;
        for (int pause = 0; pause <= 2; pause++) {
            try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
                var instance = id == null ? process.definition.instance(Map.of("path", ""))
                        : reader.find(process.definition, id).orElseThrow();
                id = instance.id();
                if (pause == 2) {
                    assertEquals("nn", process.run(instance));
                    break;
                }
                instance.start();
                untilPaused(id, Instant.now().plus(Duration.ofMinutes(59)));
            }
            // A stop during the same pause does not change its end.
            assertEquals(1, update("update task.pause set ends_at = ends_at - interval '30 minutes' where workflow_id = ?", id));
            try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
                reader.find(process.definition, id).orElseThrow().start();
                Thread.sleep(500);
            }
            assertEquals(1, update("update task.pause set ends_at = ends_at - interval '30 minutes' where workflow_id = ? "
                    + "and ends_at < clock_timestamp() + interval '31 minutes'", id));
        }
        assertEquals(0, update("update task.pause set ends_at = ends_at where workflow_id = ?", id));
    }

    private void untilPaused(String workflow, Instant after) throws Exception {
        for (long end = System.nanoTime() + 10_000_000_000L; update("update task.pause set ends_at = ends_at "
                + "where workflow_id = ? and ends_at > ?::timestamptz", workflow, after.toString()) == 0; Thread.sleep(20)) {
            assertTrue(System.nanoTime() < end, "no pause that ends after " + after);
        }
    }

    /** The first attempt left its record, because it did not complete. */
    @Test
    void theNextAttemptBeginsItsOwnPause() throws Exception {
        Workflow workflow = WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: agentic-test, name: impatient, version: '1.0.0' }
                do:
                  - ask:
                      try: [ group: { do: [ pause: { wait: PT1H } ], timeout: { after: { milliseconds: 1500 } } } ]
                      catch: { retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } } }
                """, WorkflowFormat.YAML);
        try (var process = new Process(newApplication(), workflow, Integer.MAX_VALUE, null, true)) {
            var instance = process.definition.instance(Map.of());
            instance.start();
            untilPaused(instance.id(), Instant.now());
            untilPaused(instance.id(), Instant.now().plus(Duration.ofHours(1))); // Later than the first one can end.
            instance.cancel();
        }
    }

    /** A restart gives a step no more time, but one that has to go on gets at least a minute for that. */
    @ParameterizedTest
    @ValueSource(strings = {
            "hold: { wait: PT3H, timeout: { after: PT1H } }",
            "group: { do: [ set: { set: { a: 1 } }, hold: { wait: PT3H } ], timeout: { after: PT1H } }",
            "loop: { for: { in: '${ [1, 2] }' }, do: [ hold: { wait: PT3H } ], timeout: { after: PT1H } }",
            "branches: { fork: { branches: [ hold: { wait: PT3H } ] }, timeout: { after: PT1H } }",
            "attempts: { try: [ hold: { wait: PT3H } ], catch: { retry: { limit: { duration: PT1H } } } }",
            "attempts: { try: [ hold: { wait: PT3H } ], catch: { do: [ set: { set: { a: 1 } } ] }, timeout: { after: PT1H } }"})
    void aTimeLimitGoesOnAfterARestart(String step) throws Exception {
        Workflow workflow = workflowWith(step);
        String application = newApplication();
        String id;
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
            var instance = process.definition.instance(Map.of());
            id = instance.id();
            instance.start();
            assertBetween(Duration.ofMinutes(59), Duration.ofHours(1), left(id));
        }
        assertEquals(1, earlier(id, "30 minutes"));
        for (int restart = 0; restart < 2; restart++) { // The second one does not begin with the time that was left at the first.
            try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
                reader.find(process.definition, id).orElseThrow().start();
                assertBetween(Duration.ofMinutes(29), Duration.ofMinutes(30), left(id));
            }
        }
        assertEquals(1, earlier(id, "40 minutes"));
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
            var instance = reader.find(process.definition, id).orElseThrow();
            instance.start();
            assertBetween(Duration.ofSeconds(50), Duration.ofMinutes(1), left(id));
        }
        assertEquals(1, earlier(id, "0 minutes"), "the record stays as it was");
    }

    private static Workflow workflowWith(String step) throws Exception {
        return WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: agentic-test, name: limited, version: '1.0.0' }
                do:
                  - %s
                """.formatted(step), WorkflowFormat.YAML);
    }

    private int earlier(String workflow, String interval) throws SQLException {
        return update("update task.time_limit set ends_at = ends_at - ?::interval where workflow_id = ?", interval, workflow);
    }

    /** Nothing is made again, so its time is over at once if it ended while no process ran. */
    @Test
    void aStepThatOnlyWaitsEndsAtItsTime() throws Exception {
        Workflow workflow = workflowWith("""
                ask:
                      try: [ hold: { listen: { to: { one: { with: { type: never } } } }, timeout: { after: PT1H } } ]
                      catch: { errors: { with: { status: 408 } }, do: [ give-up: { set: { path: late } } ] }""");
        String application = newApplication();
        String id;
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
            var instance = process.definition.instance(Map.of());
            id = instance.id();
            instance.start();
            left(id);
        }
        assertEquals(1, earlier(id, "61 minutes"));
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
            assertEquals("late", process.run(reader.find(process.definition, id).orElseThrow()));
        }
    }

    /** A step that ended leaves no time limit for its next run, and a short limit is not worth a record. */
    @Test
    void onlyALongTimeLimitOfARunningStepIsRecorded() throws Exception {
        Workflow workflow = workflowWith("""
                group: { do: [ set: { set: { path: '${ (.path // "") + "g" }' } } ], timeout: { after: PT1H } }
                  - again: { switch: [ once: { when: '${ .path == "g" }', then: group }, done: { then: short } ] }
                  - short: { do: [ hold: { wait: PT3H } ], timeout: { after: PT1M } }""");
        String application = newApplication();
        String id;
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
            var instance = process.definition.instance(Map.of());
            id = instance.id();
            instance.start();
            assertBetween(Duration.ofSeconds(50), Duration.ofMinutes(1), left(id));
            assertEquals(0, earlier(id, "0 minutes"));
        }
        try (var process = new Process(application, workflow, Integer.MAX_VALUE, null, true)) {
            reader.find(process.definition, id).orElseThrow().start();
            assertBetween(Duration.ofSeconds(50), Duration.ofMinutes(1), left(id));
        }
    }

    /** The records of failures go with the others, and a workflow without records does not leave any. */
    @Test
    void theRecordsOfFailuresAreRemovedAtTheEnd() throws Exception {
        String application = newApplication();
        try (var process = new Process(application, IN_THE_SECOND_ROUND)) {
            var instance = process.definition.instance(Map.of());
            assertEquals(null, process.run(instance));
            assertTrue(update("update task.handled_failure set attempt = attempt where workflow_id = ?", instance.id()) > 0);
            instance.cancel();
            for (long end = System.nanoTime() + 10_000_000_000L; completed(instance.id()).size() > 0; Thread.sleep(20)) {
                assertTrue(System.nanoTime() < end);
            }
            assertEquals(0, update("update task.handled_failure set attempt = attempt where workflow_id = ?", instance.id()));
            assertEquals(0, update("update task.step_place set number = number where workflow_id = ?", instance.id()));
        }
    }

    @Test
    void aWorkflowThatCannotBeRestoredDoesNotStopTheOthers() throws Exception {
        String application = newApplication();
        String before = crashed(application, 3);
        String damaged = crashed(application, 5);
        String unknown = crashed(application, 1);
        String after = crashed(application, IN_THE_SECOND_ROUND);
        assertTrue(update("update taskinfoentity set model = '\\x7f' where workflowinstanceid = ?", damaged) > 0);
        for (String table : List.of("taskinfoentity set jsonpointer = 'do/0/other' where workflowinstanceid",
                "task.step_place set position = 'do/0/other' where workflow_id")) {
            assertEquals(1, update("update " + table + " = ?", unknown));
        }

        try (var process = new Process(application, Integer.MAX_VALUE)) {
            List<WorkflowInstance> restored;
            try (var all = reader.scanAll(process.definition, application)) {
                restored = all.toList();
            }
            assertEquals(List.of(before, after), restored.stream().map(WorkflowInstance::id).toList());
            for (WorkflowInstance instance : restored) {
                assertEquals(PATH + PATH, process.run(instance));
            }
            for (String refused : List.of(damaged, unknown)) {
                assertThrows(UnrestorableStepsException.class, () -> reader.find(process.definition, refused));
            }
        }
    }

    /** The earlier version recorded steps without the lists around them. */
    @Test
    void recordsOfAnEarlierVersionAreUsedIfNoStepWasRepeated() throws Exception {
        String application = newApplication();
        String once = crashed(application, 2); // The first attempt of the first round.
        String repeated = crashed(application, IN_THE_SECOND_ROUND);
        for (String workflow : List.of(once, repeated)) {
            assertTrue(update("delete from task.step_place where workflow_id = ?", workflow) > 0);
            update("delete from task.handled_failure where workflow_id = ?", workflow);
        }
        try (var process = new Process(application, Integer.MAX_VALUE)) {
            assertEquals(PATH + PATH, process.run(reader.find(process.definition, once).orElseThrow()));
            var refused = assertThrows(UnrestorableStepsException.class, () -> reader.find(process.definition, repeated));
            assertTrue(refused.getMessage().contains("earlier version"), refused.getMessage());
        }
    }
}
