package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkiverse.flow.persistence.common.FlowPersistenceConfig;
import io.quarkiverse.flow.persistence.common.hashing.HashingPersistenceConfig;
import io.quarkus.runtime.StartupEvent;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.persistence.PersistenceWorkflowInfo;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The engine does not know a workflow before its start. The reconciler has to (ADR 0019, amendment 2027-01-01). */
class HeldWorkflowsTest {

    private static WorkflowDefinition definition(WorkflowApplication application) throws Exception {
        return application.workflowDefinition(WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: test, name: held, version: '1.0.0' }
                do:
                  - answer: { set: { answer: 42 } }
                """, WorkflowFormat.YAML));
    }

    private static WorkflowInstance restored(WorkflowDefinition definition, String id) {
        return RestoredWorkflowInstance.of(definition, new PersistenceWorkflowInfo(id, Instant.now(),
                definition.application().modelFactory().fromAny(Map.of()), null, Map.of(), Map.of()));
    }

    @Test
    void aRestoredWorkflowIsFoundAndNotStartedUntilSomebodyStartsIt() throws Exception {
        try (var application = WorkflowApplication.builder().build()) {
            var definition = definition(application);
            var workflow = restored(definition, "one");

            assertEquals(WorkflowStatus.PENDING, workflow.status());
            assertTrue(definition.activeInstance("one").isEmpty(), "the engine knows it from its start on");
            assertSame(workflow, HeldWorkflows.find(definition, "one").orElseThrow());
            assertSame(workflow, restored(definition, "one"), "it is not restored twice");
            assertEquals(List.of("one"), HeldWorkflows.ids(definition));

            workflow.start().get(10, TimeUnit.SECONDS);
            assertTrue(HeldWorkflows.find(definition, "one").isEmpty(), "it has completed");
            assertEquals(List.of(), HeldWorkflows.ids(definition));
        }
    }

    @Test
    void aWorkflowThatEndedWithoutAStartIsHeldNoMore() throws Exception {
        try (var application = WorkflowApplication.builder().build()) {
            var definition = definition(application);
            restored(definition, "one");
            RestoredWorkflowInstance.end(definition, "one");
            assertTrue(HeldWorkflows.find(definition, "one").isEmpty());
        }
    }

    @Test
    void applicationsWithEqualDefinitionsDoNotShareTheirWorkflows() throws Exception {
        try (var first = WorkflowApplication.builder().build(); var second = WorkflowApplication.builder().build()) {
            var one = definition(first);
            var other = definition(second);
            assertEquals(one, other);
            restored(one, "one");
            assertTrue(HeldWorkflows.find(other, "one").isEmpty());
            HeldWorkflows.release(one, "one");
        }
    }

    @Test
    void theApplicationDoesNotStartIfTheEngineWouldStartRestoredWorkflowsItself() {
        var restore = new WorkflowRestore();
        restore.config = autoRestore(true);
        assertThrows(IllegalStateException.class, () -> restore.refuseTheRestoreOfFlow(new StartupEvent()));
        restore.config = autoRestore(false);
        assertDoesNotThrow(() -> restore.refuseTheRestoreOfFlow(new StartupEvent()));
    }

    private static FlowPersistenceConfig autoRestore(boolean on) {
        return new FlowPersistenceConfig() {
            @Override public boolean autoRestore() {
                return on;
            }
            @Override public Optional<List<String>> excludeWorkflows() {
                return Optional.empty();
            }
            @Override public Optional<Duration> scanInterval() {
                return Optional.empty();
            }
            @Override public HashingPersistenceConfig hashing() {
                return null;
            }
        };
    }
}
