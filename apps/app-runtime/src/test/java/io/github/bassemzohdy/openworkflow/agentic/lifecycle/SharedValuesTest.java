package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CheckpointingWriter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceOperations;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceReader;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceWriter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceWriter;
import io.serverlessworkflow.impl.persistence.WorkflowPersistenceListener;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingCoordinator;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Larger values of a workflow are stored once, and its steps refer to them. Whoever stores one a second time violates the
 * key, which fails the checkpoint and holds all workflows of the process.
 */
@QuarkusTest
class SharedValuesTest {
    private static final String TEXT = "A text that is long enough to be stored once for all steps that have it. ".repeat(4);

    @Inject JpaInstanceWriter writer;
    @Inject JpaInstanceReader reader;
    @Inject JpaInstanceOperations operations;
    @Inject DataSource data;

    /** The checkpoint of a step, which the test writes itself. */
    private record Checkpoint(WorkflowContextData workflow, TaskContextData step, CompletableFuture<Void> written) {
    }

    /** Runs when a checkpoint of this thread is committed, but before the engine's module knows it. */
    @ApplicationScoped
    static class AfterCommit {
        static final ThreadLocal<Runnable> NEXT = new ThreadLocal<>();

        void committed(@Observes(during = TransactionPhase.AFTER_SUCCESS) @Priority(1) HashMappingCoordinator values) {
            Runnable next = NEXT.get();
            NEXT.remove();
            if (next != null) {
                next.run();
            }
        }
    }

    /** A workflow application that keeps the records of its ended workflows. */
    private final class Process implements AutoCloseable {
        final BlockingQueue<Checkpoint> branches = new LinkedBlockingQueue<>();
        final PersistenceCommitGate gate = new PersistenceCommitGate(Duration.ofSeconds(20), Clock.systemUTC());
        final WorkflowApplication application;
        final WorkflowDefinition definition;

        Process(boolean testWritesTheBranches) throws Exception {
            var keeping = (PersistenceInstanceWriter) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {PersistenceInstanceWriter.class}, (proxy, method, arguments) -> {
                        switch (method.getName()) {
                            case "close":
                                return null;
                            case "completed":
                                return CompletableFuture.completedFuture(null);
                            case "taskCompleted":
                                var step = (TaskContextData) arguments[1];
                                if (testWritesTheBranches && List.of("first", "second").contains(step.taskName())) {
                                    var checkpoint = new Checkpoint((WorkflowContextData) arguments[0], step,
                                            new CompletableFuture<>());
                                    branches.add(checkpoint);
                                    return checkpoint.written();
                                }
                                return method.invoke(writer, arguments);
                            default:
                                return method.invoke(writer, arguments);
                        }
                    });
            application = WorkflowApplication.builder().withId("shared-values-" + UUID.randomUUID())
                    .disableLifeCycleCEPublishing().disableStatusChangePublishing()
                    .withListener(new WorkflowPersistenceListener(
                            new CheckpointingWriter(keeping, gate, (operation, checkpoint) -> { }))).build();
            definition = application.workflowDefinition(
                    WorkflowReader.readWorkflowFromClasspath("lifecycle/shared-values.yaml"));
        }

        /** The workflow has ended, stored no value twice, and its records can be read. */
        void assertEnded(WorkflowInstance instance, CompletableFuture<?> result) throws Exception {
            CompletableFuture.anyOf(result, CompletableFuture.runAsync(() -> { },
                    CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS))).get(20, TimeUnit.SECONDS);
            assertTrue(gate.status().healthy(), () -> gate.status().toString());
            assertTrue(result.isDone(), "the workflow ended");
            assertEquals(count("distinct data", instance), count("*", instance));
            var restored = reader.find(definition, instance.id()).orElseThrow().start().get(10, TimeUnit.SECONDS);
            assertEquals(TEXT + "It is kept.", restored.asMap().orElseThrow().get("text"));
        }

        @Override
        public void close() {
            application.close();
            gate.close();
        }
    }

    private long count(String what, WorkflowInstance instance) throws SQLException {
        try (var c = data.getConnection(); var q = c.prepareStatement(
                "select count(" + what + ") from hashmappinginfoentity where instance = ?")) {
            q.setString(1, instance.id());
            try (var r = q.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private void write(Checkpoint checkpoint) {
        QuarkusTransaction.requiringNew()
                .run(() -> operations.writeCompletedTask(checkpoint.workflow(), checkpoint.step()));
        checkpoint.written().complete(null);
    }

    @Test
    void aStepWhoseOutputIsAlsoItsContextStoresTheValueOnce() throws Exception {
        try (var process = new Process(false)) {
            var instance = process.definition.instance(Map.of("text", TEXT));
            process.assertEnded(instance, instance.start());
        }
    }

    @Test
    void parallelStepsThatEndAtTheSameTimeStoreTheirValueOnce() throws Exception {
        try (var process = new Process(true)) {
            var instance = process.definition.instance(Map.of("text", TEXT));
            var result = instance.start();
            Checkpoint one = process.branches.poll(10, TimeUnit.SECONDS);
            Checkpoint other = process.branches.poll(10, TimeUnit.SECONDS);
            assertNotNull(other, "both branches ended");

            var meanwhile = new CompletableFuture<Void>();
            AfterCommit.NEXT.set(() -> meanwhile.completeAsync(() -> {
                write(other);
                return null;
            }).orTimeout(10, TimeUnit.SECONDS).exceptionally(failure -> null).join());
            write(one);
            assertTrue(meanwhile.isDone(), "the other checkpoint was written in between");
            meanwhile.join();
            process.assertEnded(instance, result);
        }
    }
}
