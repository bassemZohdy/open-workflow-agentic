package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkiverse.flow.persistence.common.FlowPersistenceConfig;
import io.quarkiverse.flow.persistence.common.hashing.HashingPersistenceConfig;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCancelledEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowCompletedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionListener;
import io.serverlessworkflow.impl.lifecycle.WorkflowStartedEvent;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The engine prepares a workflow a second time, under the id that it had before a crash (WP-109). */
class PreparedAgainTest {

    private static final DefinitionRef ECHO = new DefinitionRef("test/echo", "1.0.0");
    private static final DefinitionRef UNRECORDED = new DefinitionRef("test/unrecorded", "1.0.0");

    private final List<String> reports = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Object> output = new CompletableFuture<>();
    private WorkflowApplication application;
    private FlowWorkflowEngine engine;

    @BeforeEach
    void start() throws Exception {
        application = WorkflowApplication.builder().withId("again").disableLifeCycleCEPublishing()
                .disableStatusChangePublishing().withListener(new WorkflowExecutionListener() {
                    @Override public void onWorkflowStarted(WorkflowStartedEvent event) {
                        reports.add("started " + event.workflowContext().instanceData().id());
                    }
                    @Override public void onTaskStarted(TaskStartedEvent event) {
                        reports.add("step " + event.taskContext().taskName());
                    }
                    @Override public void onWorkflowCancelled(WorkflowCancelledEvent event) {
                        reports.add("cancelled " + event.workflowContext().instanceData().id());
                    }
                    @Override public void onWorkflowCompleted(WorkflowCompletedEvent event) {
                        output.complete(event.output().asJavaObject());
                    }
                }).build();
        for (String name : List.of("echo", "unrecorded")) {
            application.workflowDefinition(WorkflowReader.readWorkflowFromString("""
                    document: { dsl: '1.0.3', namespace: test, name: %s, version: '1.0.0' }
                    do:
                      - answer: { set: { answer: '${ .question }' } }
                    """.formatted(name), WorkflowFormat.YAML));
        }
        engine = new FlowWorkflowEngine(application);
        engine.persistence = new FlowPersistenceConfig() {
            @Override public boolean autoRestore() {
                return true;
            }
            @Override public Optional<List<String>> excludeWorkflows() {
                return Optional.of(List.of("test:other:1.0.0", "test:unrecorded:1.0.0"));
            }
            @Override public Optional<Duration> scanInterval() {
                return Optional.empty();
            }
            @Override public HashingPersistenceConfig hashing() {
                return null;
            }
        };
    }

    @AfterEach
    void close() {
        application.close();
    }

    @Test
    void theWorkflowStartsFromTheBeginningUnderItsFormerId() throws Exception {
        assertTrue(engine.prepareAgain(ECHO, "former", Map.of("question", 42)));
        assertEquals(EngineStatus.PENDING, engine.activeInstance(ECHO, "former").orElseThrow().status());
        assertFalse(engine.prepareAgain(ECHO, "former", Map.of("question", 43)), "the engine holds it already");
        assertEquals(List.of(), reports);

        assertTrue(engine.startRestored(ECHO, "former"));

        assertEquals(Map.of("answer", 42), output.get(5, TimeUnit.SECONDS));
        // The first report is the one with which the engine stores its first record.
        assertEquals(List.of("started former", "step answer"), reports);
    }

    /** A cancellation can come before the start. */
    @Test
    void theWorkflowCanEndWithoutAStart() {
        assertTrue(engine.prepareAgain(ECHO, "former", Map.of("question", 42)));
        assertTrue(engine.end(ECHO, "former"));
        assertFalse(engine.startRestored(ECHO, "former"));
        assertEquals(List.of("cancelled former"), reports);
    }

    @Test
    void nothingIsPreparedWithoutTheDefinitionOrItsRecords() {
        assertFalse(engine.prepareAgain(new DefinitionRef("test/echo", "1.0.1"), "former", Map.of()));
        assertFalse(engine.prepareAgain(UNRECORDED, "former", Map.of()), "nothing would show that it has begun");
        assertTrue(engine.activeInstance(UNRECORDED, "former").isEmpty());
        engine.persistence = null;
        assertFalse(engine.prepareAgain(ECHO, "former", Map.of()), "nobody knows whether this engine keeps records");
        assertTrue(engine.activeInstance(ECHO, "former").isEmpty());
    }
}
