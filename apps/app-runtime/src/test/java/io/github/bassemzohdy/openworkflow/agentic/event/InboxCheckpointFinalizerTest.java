package io.github.bassemzohdy.openworkflow.agentic.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.cloudevents.CloudEvent;
import io.cloudevents.core.builder.CloudEventBuilder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxMessage;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTaskClaim;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.CheckpointRecoveryAudit;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.InboxCheckpointFinalizer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.InboxCheckpointMarker;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcEventInbox;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxCheckpointProof;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxDispatch;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxTaskLease;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcOwnedInbox;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CheckpointingWriter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkiverse.flow.persistence.jpa.JpaInstanceWriter;
import io.quarkus.test.junit.QuarkusTest;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.events.InMemoryEvents;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import io.serverlessworkflow.impl.events.TypeEventRegistrationBuilder;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionListener;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceWriter;
import io.serverlessworkflow.impl.persistence.WorkflowPersistenceListener;
import jakarta.inject.Inject;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Many workflows receive their event at the same time: the real SDK, JPA writer and PostgreSQL. Finalizing a checkpoint
 * has few threads. Neither a burst of events nor a workflow that is busy afterwards may use them up, because a checkpoint
 * that is not finalized in time stops every workflow of the process.
 */
@QuarkusTest
class InboxCheckpointFinalizerTest {

    private static final String TYPE = "org.openworkflow.agentic.atomic.test";

    @Inject
    JpaInstanceWriter writer;
    @Inject
    JdbcInboxDispatch dispatch;
    @Inject
    JdbcEventInbox inbox;
    @Inject
    JdbcInboxTaskLease leases;
    @Inject
    JdbcOwnedInbox owned;
    @Inject
    JdbcInboxCheckpointProof proof;
    @Inject
    InstanceStore registry;
    @Inject
    AuditTrail audit;
    @Inject
    DataSource dataSource;

    private record Listening(Consumer<CloudEvent> callback, WorkflowContext workflow, TaskContext task) { }

    private record Decided(String engineId, InboxWait occurrence, InboxMessage message, InboxTaskClaim claim,
                           Runnable deliver) { }

    private static final class Broker extends InMemoryEvents {
        final CompletableFuture<Listening> none = new CompletableFuture<>();
        volatile CompletableFuture<Listening> next = none;

        @Override
        public TypeEventRegistration register(TypeEventRegistrationBuilder builder, Consumer<CloudEvent> callback,
                                              WorkflowContext workflow, TaskContext task) {
            TypeEventRegistration registration = super.register(builder, callback, workflow, task);
            next.complete(new Listening(callback, workflow, task));
            return registration;
        }
    }

    /** One application whose next task after the event reports itself, and is busy when the test says so. */
    private final class Fixture implements AutoCloseable {
        final Broker broker = new Broker();
        final PersistenceCommitGate gate = new PersistenceCommitGate(Duration.ofSeconds(25), Clock.systemUTC());
        final Map<String, CompletableFuture<String>> continued = new ConcurrentHashMap<>();
        final CountDownLatch free = new CountDownLatch(1);
        final List<Decided> decided = new ArrayList<>();
        final InboxCheckpointFinalizer finalizer;
        final WorkflowApplication application;
        volatile boolean busy;

        Fixture(JdbcOwnedInbox acknowledging) {
            finalizer = new InboxCheckpointFinalizer(acknowledging, leases);
            application = WorkflowApplication.builder().withId("finalize-" + UUID.randomUUID()).withEventConsumer(broker)
                    .disableLifeCycleCEPublishing().disableStatusChangePublishing()
                    .withListener(new WorkflowPersistenceListener(
                            new CheckpointingWriter(borrowed(), gate, (operation, checkpoint) -> { }, finalizer)))
                    .withListener(new WorkflowExecutionListener() {
                        @Override
                        public void onTaskStarted(TaskStartedEvent event) {
                            if (event.taskContext().taskName().equals("performEffect")) {
                                continued(event.workflowContext().instanceData().id())
                                        .complete(Thread.currentThread().getName());
                                if (busy) {
                                    awaitFree();
                                }
                            }
                        }
                    }).build();
        }

        CompletableFuture<String> continued(String engineId) {
            return continued.computeIfAbsent(engineId, id -> new CompletableFuture<>());
        }

        private void awaitFree() {
            try {
                assertTrue(free.await(60, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        /** Starts a workflow, waits for its listen, and prepares the one event that it is allowed to receive. */
        Decided waiting() throws Exception {
            return waiting(Optional.empty());
        }

        /** The same for a step with a time limit. */
        Decided waiting(Optional<InboxCheckpointMarker.TimeLimit> limit) throws Exception {
            broker.next = new CompletableFuture<>();
            var instance = application.workflowDefinition(
                    WorkflowReader.readWorkflowFromClasspath("event/atomic-receipt.yaml")).instance(Map.of());
            var request = new StartRequest("finalize-" + UUID.randomUUID(), new Subject(SubjectKind.USER, "alice"),
                    new DefinitionRef("agentic/atomic-receipt-test", "1.0.0"), Map.of(), "start");
            InstanceRecord row = registry.insertIfAbsent(
                    InstanceRecord.starting(UlidGenerator.shared().next(), request, now()), "test.start").record();
            for (InstanceStatus status : List.of(InstanceStatus.RUNNING, InstanceStatus.WAITING)) {
                row = registry.replace(row.successor(now(), status, instance.id(), 0, null, null), row.version(),
                        "test.finalize", row.owner());
            }
            instance.start();
            Listening listening = broker.next.get(10, TimeUnit.SECONDS);
            InboxWait wait = new InboxWait(row.tenant(), row.id(), application.id(), instance.id(), "agentic",
                    "atomic-receipt-test", "1.0.0", listening.task().position().jsonPointer(),
                    listening.task().iteration(), "orders", TYPE, "a".repeat(64), Duration.ofMinutes(5));
            InboxMessage message = new InboxMessage(row.tenant(), "urn:test:finalize", UUID.randomUUID().toString(),
                    TYPE, row.id(), wait.route(), "{}");
            dispatch.register(wait);
            inbox.receive(message, now().plusSeconds(600));
            InboxTaskClaim claim = leases.acquire(wait.task(), "finalize-owner", Duration.ofSeconds(30)).orElseThrow()
                    .claim();
            owned.match(claim, wait, message);
            var reserved = owned.reserve(claim, wait).orElseThrow();
            InboxCheckpointMarker.install(listening.workflow(), listening.task(), reserved, claim, limit);
            CloudEvent event = CloudEventBuilder.v1().withId(message.eventId()).withSource(URI.create(message.source()))
                    .withType(TYPE).withData("application/json", "{}".getBytes(StandardCharsets.UTF_8)).build();
            Decided one = new Decided(instance.id(), wait, message, claim, () -> listening.callback().accept(event));
            decided.add(one);
            return one;
        }

        void awaitStop() throws InterruptedException {
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (gate.status().healthy()) {
                assertTrue(System.nanoTime() < limit, "the process goes on");
                Thread.sleep(5);
            }
        }

        @Override
        public void close() {
            free.countDown();
            gate.close();
            application.close();
            finalizer.close();
            decided.forEach(one -> leases.release(one.claim()));
        }
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    /** The injected writer, without letting the test's own application close it. */
    private PersistenceInstanceWriter borrowed() {
        return (PersistenceInstanceWriter) Proxy.newProxyInstance(PersistenceInstanceWriter.class.getClassLoader(),
                new Class<?>[] {PersistenceInstanceWriter.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("close")) {
                        return null;
                    }
                    try {
                        return method.invoke(writer, arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    /** More events at once than the finalizer has threads and places to wait, while its audit is slow. */
    @Test
    void aBurstOfEventsStopsNoWorkflow() throws Exception {
        CompletableFuture<Void> audited = new CompletableFuture<>();
        AtomicInteger finalizing = new AtomicInteger();
        JdbcOwnedInbox slow = new JdbcOwnedInbox(dataSource, leases, inbox, proof, audit, Clock.systemUTC(), event -> {
            finalizing.incrementAndGet();
            audited.join();
            CheckpointRecoveryAudit.record(dataSource, event);
        });
        try (Fixture fixture = new Fixture(slow)) {
            for (int i = 0; i < 24; i++) {
                fixture.waiting();
            }
            fixture.decided.forEach(one -> one.deliver().run());
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            for (Decided one : fixture.decided) {
                while (!proof.consumed(one.occurrence(), one.message())) {
                    assertTrue(System.nanoTime() < limit, "every task checkpoint commits before it is finalized");
                    Thread.sleep(5);
                }
            }
            assertTrue(finalizing.get() > 0);
            assertTrue(fixture.continued.isEmpty(), "nobody continues before the finalization");
            audited.complete(null);
            for (Decided one : fixture.decided) {
                fixture.continued(one.engineId()).get(15, TimeUnit.SECONDS);
            }
            assertTrue(fixture.gate.status().healthy(), () -> "the burst stopped every workflow: " + fixture.gate.status());
        } finally {
            audited.complete(null);
        }
    }

    /** As the next run of a step does when it takes the event over. */
    private void takeOver(InboxWait wait) throws SQLException {
        try (var connection = dataSource.getConnection(); var update = connection.prepareStatement(
                "update inbox.delivery set state = 'EXPIRED' where tenant = ? and instance_id = ? and wait_key = ?")) {
            update.setString(1, wait.tenant());
            update.setString(2, wait.instanceId().value());
            update.setString(3, wait.key());
            assertEquals(1, update.executeUpdate());
        }
    }

    /** The step is not completed then, and its event is not used up. Nothing else is disturbed. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCheckpointThatComesTooLateForTheTimeLimitIsRolledBack(boolean takenOver) throws Exception {
        try (Fixture fixture = new Fixture(owned)) {
            Decided late = fixture.waiting(Optional.of(new InboxCheckpointMarker.TimeLimit(now(), now().plusSeconds(5))));
            if (takenOver) {
                takeOver(late.occurrence());
            }
            late.deliver().run();
            Decided other = fixture.waiting(Optional.of(
                    new InboxCheckpointMarker.TimeLimit(now().plusSeconds(20), now().plusSeconds(25))));
            other.deliver().run();
            fixture.continued(other.engineId()).get(10, TimeUnit.SECONDS);
            assertTrue(fixture.gate.status().healthy());
            assertEquals(1, fixture.gate.status().heldCalls());
            assertFalse(proof.consumed(late.occurrence(), late.message()));
            assertFalse(fixture.continued.containsKey(late.engineId()));
        }
    }

    @Test
    void aCheckpointThatLostItsEventInTimeStopsTheProcess() throws Exception {
        try (Fixture fixture = new Fixture(owned)) {
            Decided one = fixture.waiting(Optional.of(
                    new InboxCheckpointMarker.TimeLimit(now().plusSeconds(20), now().plusSeconds(25))));
            takeOver(one.occurrence());
            one.deliver().run();
            fixture.awaitStop();
            assertFalse(proof.consumed(one.occurrence(), one.message()));
            assertTrue(fixture.continued.isEmpty());
        }
    }

    /** The engine may have gone on without the event already, so only a restart from the records is safe. */
    @Test
    void aTimeLimitThatPassesAfterTheCommitStopsTheProcess() throws Exception {
        try (Fixture fixture = new Fixture(owned)) {
            Decided one = fixture.waiting(Optional.of(new InboxCheckpointMarker.TimeLimit(now().plusSeconds(20), now())));
            one.deliver().run();
            fixture.awaitStop();
            assertTrue(proof.consumed(one.occurrence(), one.message()));
            assertTrue(fixture.continued.isEmpty());
        }
    }

    /** What a workflow does after its event takes as long as it takes. It must not take the finalizer's threads. */
    @Test
    void aWorkflowThatIsBusyAfterItsEventHoldsUpNoOther() throws Exception {
        try (Fixture fixture = new Fixture(owned)) {
            fixture.busy = true;
            for (int i = 0; i < 4; i++) {
                fixture.waiting().deliver().run();
            }
            Decided last = fixture.waiting();
            last.deliver().run();
            for (Decided one : fixture.decided) {
                String thread = fixture.continued(one.engineId()).get(10, TimeUnit.SECONDS);
                assertTrue(!thread.startsWith("inbox-checkpoint"), "a workflow continued on " + thread);
            }
            assertTrue(fixture.gate.status().healthy());
            assertEquals(0, fixture.gate.status().heldCalls());
        }
    }
}
