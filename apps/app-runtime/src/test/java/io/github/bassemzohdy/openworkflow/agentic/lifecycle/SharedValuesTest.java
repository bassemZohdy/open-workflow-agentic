package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CheckpointingWriter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceOperations;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceReader;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceWriter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.narayana.jta.QuarkusTransactionException;
import io.quarkus.test.junit.QuarkusTest;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.marshaller.WorkflowOutputBuffer;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceWriter;
import io.serverlessworkflow.impl.persistence.WorkflowPersistenceListener;
import io.serverlessworkflow.impl.persistence.hashing.HashFactory;
import io.serverlessworkflow.impl.persistence.hashing.HashItem;
import io.serverlessworkflow.impl.persistence.hashing.HashMappingCoordinator;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
    @Inject HashFactory hashes;
    @Inject Event<HashMappingCoordinator> checkpoints;
    @Inject DataSource data;

    /** The pool warns if a checkpoint still has a connection when it is committed. */
    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private final Logger pool = Logger.getLogger("io.agroal.pool");
    private final Handler listener = new Handler() {
        @Override
        public void publish(LogRecord entry) {
            if (entry.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(entry.getMessage() + List.of(entry.getParameters()));
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void listen() {
        pool.addHandler(listener);
    }

    @AfterEach
    void noWarnings() {
        pool.removeHandler(listener);
        assertEquals(List.of(), warnings);
    }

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
            assertEquals(count("distinct data", instance.id()), count("*", instance.id()));
            var restored = reader.find(definition, instance.id()).orElseThrow().start().get(10, TimeUnit.SECONDS);
            assertEquals(TEXT + "It is kept.", restored.asMap().orElseThrow().get("text"));
        }

        @Override
        public void close() {
            application.close();
            gate.close();
        }
    }

    private long count(String what, String workflow) throws SQLException {
        try (var c = data.getConnection(); var q = c.prepareStatement(
                "select count(" + what + ") from hashmappinginfoentity where instance = ?")) {
            q.setString(1, workflow);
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

    /** Stores a larger value for each of these workflows, as a checkpoint does. */
    private void store(HashItem key, String... workflows) {
        HashMappingCoordinator checkpoint = hashes.mapCoordinator(workflow -> Map.of(), values -> { });
        for (String workflow : workflows) {
            checkpoint.calculateIndex(workflow, key, TEXT.getBytes(StandardCharsets.UTF_8));
        }
        checkpoints.fire(checkpoint);
    }

    private HashItem key() {
        return hashes.fromData(TEXT.getBytes(StandardCharsets.UTF_8)).orElseThrow();
    }

    @Test
    void eachWorkflowStoresItsOwnValues() throws Exception {
        String one = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        QuarkusTransaction.requiringNew().run(() -> store(key(), one, other));
        assertEquals(List.of(1L, 1L), List.of(count("*", one), count("*", other)));
    }

    @Test
    void theNextCheckpointStoresWhatAFailedOneDidNot() throws Exception {
        String workflow = UUID.randomUUID().toString();
        assertThrows(IllegalStateException.class, () -> QuarkusTransaction.requiringNew().run(() -> {
            store(key(), workflow);
            throw new IllegalStateException("the checkpoint fails");
        }));
        assertEquals(0, count("*", workflow));
        QuarkusTransaction.requiringNew().run(() -> store(key(), workflow));
        assertEquals(1, count("*", workflow));
    }

    /** The container only logs what a transactional observer throws. */
    @Test
    void aCheckpointIsNotCommittedWithoutItsValues() throws Exception {
        String complete = UUID.randomUUID().toString();
        String incomplete = UUID.randomUUID().toString();
        var unwritable = new HashItem() {
            @Override
            public byte id() {
                return 1;
            }

            @Override
            public String key() {
                return "unwritable";
            }

            @Override
            public void writeKey(WorkflowOutputBuffer buffer) {
                throw new IllegalStateException("the key cannot be written");
            }
        };
        assertThrows(QuarkusTransactionException.class, () -> QuarkusTransaction.requiringNew().run(() -> {
            store(key(), complete);
            store(unwritable, incomplete);
        }));
        assertEquals(List.of(0L, 0L), List.of(count("*", complete), count("*", incomplete)));
    }
}
