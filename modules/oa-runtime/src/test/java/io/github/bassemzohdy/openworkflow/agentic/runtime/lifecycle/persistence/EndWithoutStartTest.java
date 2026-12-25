package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.EngineStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.FlowWorkflowEngine;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCancelledEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionListener;
import io.serverlessworkflow.impl.lifecycle.WorkflowFailedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowStatusEvent;
import io.serverlessworkflow.impl.persistence.PersistenceWorkflowInfo;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The engine ends a workflow that it has not started in this process (WP-109). None of the steps may run. */
class EndWithoutStartTest {

    private static final DefinitionRef STEPS = new DefinitionRef("test/steps", "1.0.0");
    private static final DefinitionRef WAITS = new DefinitionRef("test/waits", "1.0.0");
    /** What an ordinary cancellation reports to the registry and to the engine's store. */
    private static final List<String> CANCELLED = List.of("status CANCELLED", "cancelled");

    /** Every report of the engine except the changes between running and waiting, by workflow. */
    private final Map<String, List<String>> reports = new java.util.concurrent.ConcurrentHashMap<>();
    private WorkflowApplication application;
    private FlowWorkflowEngine engine;

    @BeforeEach
    void start() throws Exception {
        application = WorkflowApplication.builder().withId("end").disableLifeCycleCEPublishing()
                .disableStatusChangePublishing().withListener(new WorkflowExecutionListener() {
                    private void add(String id, String report) {
                        reports.computeIfAbsent(id, workflow -> new CopyOnWriteArrayList<>()).add(report);
                    }
                    @Override public void onWorkflowStarted(WorkflowStartedEvent event) {
                        add(event.workflowContext().instanceData().id(), "started");
                    }
                    @Override public void onTaskStarted(TaskStartedEvent event) {
                        add(event.workflowContext().instanceData().id(), "step " + event.taskContext().taskName());
                    }
                    @Override public void onWorkflowCompleted(WorkflowCompletedEvent event) {
                        add(event.workflowContext().instanceData().id(), "completed");
                    }
                    @Override public void onWorkflowFailed(WorkflowFailedEvent event) {
                        add(event.workflowContext().instanceData().id(), "failed");
                    }
                    @Override public void onWorkflowCancelled(WorkflowCancelledEvent event) {
                        add(event.workflowContext().instanceData().id(), "cancelled");
                    }
                    @Override public void onWorkflowStatusChanged(WorkflowStatusEvent event) {
                        if (event.status() != WorkflowStatus.RUNNING && event.status() != WorkflowStatus.WAITING) {
                            add(event.workflowContext().instanceData().id(), "status " + event.status());
                        }
                    }
                }).build();
        application.workflowDefinition(WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.3', namespace: test, name: steps, version: '1.0.0' }
                do:
                  - first: { set: { result: first } }
                  - second: { set: { result: second } }
                """, WorkflowFormat.YAML));
        application.workflowDefinition(WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.3', namespace: test, name: waits, version: '1.0.0' }
                do:
                  - pause: { wait: { minutes: 1 } }
                """, WorkflowFormat.YAML));
        engine = new FlowWorkflowEngine(application);
    }

    @AfterEach
    void close() {
        application.close();
    }

    private WorkflowDefinition definition() {
        return application.workflowDefinitions().entrySet().stream()
                .filter(entry -> entry.getKey().name().equals("steps")).findFirst().orElseThrow().getValue();
    }

    /** As the engine holds a workflow after a restart: its first step is done, and it has not gone on yet. */
    private WorkflowInstance held(String id) {
        return RestoredWorkflowInstance.of(definition(), new PersistenceWorkflowInfo(id, Instant.now(),
                application.modelFactory().fromAny(Map.of()), WorkflowStatus.RUNNING, Map.of(), Map.of()));
    }

    private void assertGone(String id) {
        assertTrue(engine.activeInstance(STEPS, id).isEmpty());
        assertFalse(engine.startRestored(STEPS, id));
        assertFalse(engine.cancel(STEPS, id));
    }

    @Test
    void aWorkflowThatIsHeldBackEnds() {
        WorkflowInstance held = held("held");
        assertFalse(engine.cancel(STEPS, "held"), "the engine itself refuses this");

        assertTrue(engine.end(STEPS, "held"));

        assertEquals(CANCELLED, reports.get("held"));
        assertGone("held");
        assertThrows(Exception.class, () -> held.start().get(5, TimeUnit.SECONDS), "nobody can start it any more");
        assertEquals(CANCELLED, reports.get("held"));
    }

    @Test
    void aWorkflowThatTheEngineDoesNotHoldEndsInTheSameWay() {
        assertTrue(engine.end(STEPS, "not-restored"));

        assertEquals(CANCELLED, reports.get("not-restored"));
        assertGone("not-restored");
    }

    @Test
    void aPreparedWorkflowIsDiscardedForGood() {
        var launch = engine.prepare(STEPS, Map.of());
        String id = launch.engineInstanceId();
        assertEquals(EngineStatus.PENDING, engine.activeInstance(STEPS, id).orElseThrow().status());

        assertTrue(launch.discard());

        assertEquals(CANCELLED, reports.get(id));
        assertGone(id);
        assertThrows(IllegalStateException.class, launch::start);
        assertFalse(launch.discard());
        assertEquals(CANCELLED, reports.get(id));
    }

    @Test
    void aStartedWorkflowIsLeftAlone() {
        var launch = engine.prepare(WAITS, Map.of());
        String id = launch.engineInstanceId();
        launch.start();

        assertFalse(engine.end(WAITS, id));

        assertNotEquals(EngineStatus.CANCELLED, engine.activeInstance(WAITS, id).orElseThrow().status());
        assertEquals(List.of("started", "step pause"), reports.get(id));
        assertTrue(engine.cancel(WAITS, id));
    }

    @Test
    void aWorkflowWhoseDefinitionIsUnknownIsRefused() {
        assertFalse(engine.end(new DefinitionRef("test/unknown", "1.0.0"), "unknown"));
        assertFalse(engine.end(new DefinitionRef("test/steps", "2.0.0"), "unknown"));
    }

    /** Whichever comes first: the workflow runs to its end, or none of its steps runs. */
    @Test
    void oneOfTwoWinsWhenTheWorkflowIsStartedAndEndedAtTheSameTime() throws Exception {
        try (var threads = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 500; round++) {
                String id = "race-" + round;
                held(id);
                var together = new CyclicBarrier(2);
                var start = threads.submit(() -> {
                    together.await();
                    return engine.startRestored(STEPS, id);
                });
                var end = threads.submit(() -> {
                    together.await();
                    return engine.end(STEPS, id);
                });
                boolean started = start.get(10, TimeUnit.SECONDS);
                boolean ended = end.get(10, TimeUnit.SECONDS);
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (engine.activeInstance(STEPS, id).isPresent()) {
                    assertTrue(System.nanoTime() < limit, id + " does not end: " + reports.get(id));
                    Thread.onSpinWait();
                }
                List<String> seen = reports.get(id);
                if (started) {
                    assertEquals(1, seen.stream().filter("completed"::equals).count(), id + seen);
                    assertTrue(seen.contains("step first") && seen.contains("step second"), id + seen);
                } else {
                    assertTrue(ended, id + seen);
                    assertEquals(CANCELLED, seen, id);
                }
            }
        }
    }
}
