package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.cloudevents.CloudEvent;
import io.cloudevents.core.builder.CloudEventBuilder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.events.InMemoryEvents;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Which steps of a workflow can wait for a person, and until when they can be woken, with the engine itself. */
class HumanWakeRegistrationsTest {

    private static final Duration RESERVE = Duration.ofMillis(500);
    private static final String LISTEN = "listen: { to: { one: { with: { type: io.openworkflow.human.decision.v1 } } } }";

    private volatile Runnable otherStepLeft = () -> { };
    private volatile boolean transportClosed;
    private final InMemoryEvents transport = new InMemoryEvents() {
        @Override
        public void unregister(TypeEventRegistration registration) {
            super.unregister(registration);
            otherStepLeft.run();
        }

        @Override
        public void close() throws Exception {
            super.close();
            transportClosed = true;
        }
    };
    private final HumanWakeRegistrations registrations = new HumanWakeRegistrations(transport, 2, RESERVE);
    private final WorkflowApplication application = WorkflowApplication.builder().withEventConsumer(registrations)
            .disableLifeCycleCEPublishing().disableStatusChangePublishing().build();

    @AfterEach
    void close() {
        application.close();
    }

    private WorkflowDefinition definition(String more, String steps) throws Exception {
        String document = "document: { dsl: '1.0.0', namespace: test, name: human, version: '1.0.0' }\n" + more
                + "\ndo:\n" + steps.indent(2);
        return application.workflowDefinition(WorkflowReader.readWorkflowFromString(document, WorkflowFormat.YAML));
    }

    private WorkflowInstance instance(String steps) throws Exception {
        return definition("use: { retries: { limited: { limit: { attempt: { duration: PT1M } } } }, functions: { ask: { "
                + LISTEN + " } } }", steps).instance(Map.of());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < limit, "timed out");
            TimeUnit.MILLISECONDS.sleep(2);
        }
    }

    private HumanWakeRegistrations.Handle listening(String steps) throws Exception {
        instance(steps).start();
        await(() -> registrations.listening().size() == 1);
        return registrations.listening().getFirst();
    }

    private static CloudEvent decision(String outcome) {
        return CloudEventBuilder.v1().withId("1").withSource(URI.create(HumanDecisionWake.SOURCE))
                .withType(HumanDecisionWake.TYPE).withData("application/json",
                        ("{\"outcome\":\"" + outcome + "\"}").getBytes()).build();
    }

    private static Throwable failure(CompletableFuture<WorkflowModel> done) {
        Throwable failure = assertThrows(ExecutionException.class, () -> done.get(10, TimeUnit.SECONDS));
        while (failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "- ask: { listen: { to: { any: [ { with: { type: io.openworkflow.human.decision.v1 } }, { with: { type: x } } ] } } }",
            "- ask: { listen: { to: { all: [ { with: { type: io.openworkflow.human.decision.v1 } }, { with: { type: x } } ] } } }",
            "- ask: { " + LISTEN + ", foreach: { item: event, do: [ { note: { set: { a: 1 } } } ] } }",
            "- hurry: { try: [ { ask: { " + LISTEN + " } } ], catch: { retry: { limit: { duration: PT1M } } } }",
            "- hurry: { try: [ { ask: { " + LISTEN + " } } ], catch: { retry: limited } }",
            "- hurry: { try: [ { deep: { do: [ { ask: { " + LISTEN + " } } ] } } ], catch: { retry: limited } }",
    })
    void aStepThatCouldNotBeWokenReliablyFailsAtOnce(String steps) throws Exception {
        assertInstanceOf(IllegalArgumentException.class, failure(instance(steps).start()));
        assertEquals(List.of(), registrations.listening());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "- ask: { " + LISTEN + " }",
            "- ask: { listen: { to: { one: { with: { type: io.openworkflow.human.decision.v1, "
                    + "source: 'urn:openworkflow:human-decision' } } } } }",
            "- each: { for: { each: item, in: '${ [1] }' }, do: [ { ask: { " + LISTEN + " } } ] }",
            "- both: { fork: { branches: [ { one: { do: [ { ask: { " + LISTEN + " } } ] } } ] } }",
            "- again: { try: [ { ask: { " + LISTEN + " } } ], catch: { retry: { limit: { attempt: { count: 3 } } } } }",
            "- shared: { call: ask }",
    })
    void aStepWaitsForAPersonAndNoPublishedEventCanAnswer(String steps) throws Exception {
        AtomicInteger begun = new AtomicInteger();
        registrations.onListen(begun::incrementAndGet);
        WorkflowInstance instance = instance(steps);
        CompletableFuture<WorkflowModel> done = instance.start();
        await(() -> begun.get() == 1);
        HumanWakeRegistrations.Handle step = registrations.listening().getFirst();
        assertTrue(step.isCurrent());
        assertFalse(step.isTooLate());
        assertTrue(step.remaining().isEmpty(), "nothing limits its time");

        transport.publish(decision("APPROVE")).get(5, TimeUnit.SECONDS);
        assertEquals(WorkflowStatus.WAITING, instance.status());

        step.registration().consumer().accept(decision("APPROVE"));
        done.get(10, TimeUnit.SECONDS);
        assertFalse(step.isCurrent());
        assertEquals(List.of(), registrations.listening());
    }

    @ParameterizedTest
    @ValueSource(strings = {"data: { outcome: APPROVE }", "subject: bob", "id: '1'", "source: 'urn:other'",
            "source: 'urn:openworkflow:human-decision', subject: bob"})
    void aDefinitionThatAsksForAnotherHumanDecisionIsRefused(String more) {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> instance("- ask: { listen: { to: { one: { with: { "
                + "type: io.openworkflow.human.decision.v1, " + more + " } } } } }")).getMessage()
                .contains("can only name the event type"));
        String correlated = "- ask: { listen: { to: { one: { with: { type: io.openworkflow.human.decision.v1 }, "
                + "correlate: { task: { from: .taskId, expect: '1' } } } } } }";
        assertThrows(IllegalArgumentException.class, () -> instance(correlated));
    }

    @Test
    void aHumanDecisionCannotStartAWorkflow() {
        String schedule = "schedule: { on: { one: { with: { type: io.openworkflow.human.decision.v1 } } } }";
        assertTrue(assertThrows(IllegalArgumentException.class, () -> definition(schedule, "- go: { set: { a: 1 } }"))
                .getMessage().contains("cannot start a workflow"));
    }

    /** Its own limit, or one of a step around it: whatever the engine reaches first, less the time for a checkpoint. */
    @ParameterizedTest
    @ValueSource(strings = {
            "- ask: { " + LISTEN + ", timeout: { after: PT1M } }",
            "- ask: { " + LISTEN + ", timeout: { after: { minutes: 1 } } }",
            "- ask: { " + LISTEN + ", timeout: { after: '${ \"PT\" + \"1M\" }' } }",
            "- outer: { do: [ { ask: { " + LISTEN + " } } ], timeout: { after: PT1M } }",
            "- outer: { do: [ { ask: { " + LISTEN + ", timeout: { after: PT1H } } } ], timeout: { after: PT1M } }",
            "- outer: { do: [ { ask: { " + LISTEN + ", timeout: { after: PT1M } } } ], timeout: { after: PT1H } }",
    })
    void theFirstTimeLimitCounts(String steps) throws Exception {
        HumanWakeRegistrations.Handle step = listening(steps);
        Duration remaining = step.remaining().orElseThrow();
        Duration most = Duration.ofMinutes(1).minus(RESERVE);
        assertTrue(remaining.compareTo(most) <= 0 && remaining.compareTo(most.minusSeconds(5)) > 0, remaining.toString());
        assertTrue(step.isCurrent());
        assertFalse(step.isTooLate());
    }

    @Test
    void aLimitBeyondAllTimeIsAccepted() throws Exception {
        assertTrue(listening("- ask: { " + LISTEN + ", timeout: { after: PT8760000H } }").isCurrent());
    }

    @Test
    void theTimeThatPassedBeforeTheStepBeganCountsToo() throws Exception {
        HumanWakeRegistrations.Handle step = listening("""
                - outer:
                    do:
                      - first: { wait: { milliseconds: 1000 } }
                      - ask: { %s }
                    timeout: { after: PT1M }
                """.formatted(LISTEN));
        Duration most = Duration.ofMinutes(1).minus(RESERVE).minusSeconds(1);
        assertTrue(step.remaining().orElseThrow().compareTo(most) <= 0, step.remaining().toString());
    }

    /** The engine itself never tells that it left the step, and would record a late answer as well. */
    @Test
    void aStepCannotBeWokenShortlyBeforeItsTimeLimitAndLater() throws Exception {
        HumanWakeRegistrations.Handle step = listening("""
                - hurry:
                    try:
                      - ask: { %s, timeout: { after: { milliseconds: 1500 } } }
                    catch: { do: [ { nobody: { set: { answered: false } } } ] }
                - stay: { listen: { to: { one: { with: { type: other } } } } }
                """.formatted(LISTEN));
        assertTrue(step.isCurrent());
        await(step::isTooLate);
        assertFalse(step.isCurrent());
        assertFalse(step.begin());
        assertEquals(WorkflowStatus.WAITING, step.workflow().instance().status());

        await(() -> step.remaining().orElseThrow().plus(RESERVE).plusMillis(300).isNegative());
        assertEquals(List.of(step), registrations.listening(), "until it is released");
        registrations.release(step);
        assertEquals(List.of(), registrations.listening());
    }

    /** Whoever releases the listens does it later, and the next question must not wait for that. */
    @Test
    void aStepAsksAgainWhileItsTimedOutListenIsStillHeld() throws Exception {
        instance("""
                - patient:
                    try:
                      - ask: { %s, timeout: { after: { milliseconds: 700 } } }
                    catch: { retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 1 } } } }
                """.formatted(LISTEN)).start();
        await(() -> registrations.listening().stream().map(step -> step.task().iteration()).sorted().toList()
                .equals(List.of(1, 2)));
        for (HumanWakeRegistrations.Handle step : registrations.listening()) {
            assertEquals(step.task().iteration() == 2, step.isCurrent());
        }
    }

    @Test
    void aLimitWithoutTimeForACheckpointLeavesNoTimeToAsk() throws Exception {
        HumanWakeRegistrations.Handle step = listening("- ask: { " + LISTEN + ", timeout: { after: { milliseconds: 400 } } }");
        assertTrue(step.isTooLate());
        assertFalse(step.isCurrent());
    }

    @Test
    void onlySoManyStepsWaitAtTheSameTime() throws Exception {
        String steps = "- ask: { " + LISTEN + " }";
        CompletableFuture<WorkflowModel> first = instance(steps).start();
        CompletableFuture<WorkflowModel> second = instance(steps).start();
        await(() -> registrations.listening().size() == 2);
        assertInstanceOf(IllegalStateException.class, failure(instance(steps).start()));
        assertFalse(first.isDone() || second.isDone(), "the others go on waiting");

        registrations.listening().getFirst().registration().consumer().accept(decision("REJECT"));
        CompletableFuture.anyOf(first, second).get(10, TimeUnit.SECONDS);
        instance(steps).start();
        await(() -> registrations.listening().size() == 2);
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
                """.formatted(LISTEN));
        instance.start();
        await(() -> registrations.listening().size() == 1);
        HumanWakeRegistrations.Handle step = registrations.listening().getFirst();
        List<Boolean> meanwhile = new CopyOnWriteArrayList<>();
        otherStepLeft = () -> {
            assertEquals(List.of(step), registrations.listening(), "the engine has not left this step yet");
            meanwhile.add(step.isCurrent());
        };
        instance.cancel();
        assertEquals(List.of(false), meanwhile);
        assertFalse(step.begin());
        assertEquals(List.of(), registrations.listening());
    }

    /** A loop comes to the same step again, and an answer to the first question is none to the second. */
    @Test
    void eachPassOfALoopWaitsForItself() throws Exception {
        CompletableFuture<WorkflowModel> done = instance("- each: { for: { each: item, in: '${ [1, 2] }' }, do: [ { ask: { "
                + LISTEN + " } } ] }").start();
        await(() -> registrations.listening().size() == 1);
        HumanWakeRegistrations.Handle first = registrations.listening().getFirst();
        first.registration().consumer().accept(decision("APPROVE"));
        await(() -> registrations.listening().size() == 1 && registrations.listening().getFirst() != first);
        HumanWakeRegistrations.Handle second = registrations.listening().getFirst();
        assertFalse(first.isCurrent());
        assertTrue(second.isCurrent());
        assertEquals(1, first.task().iteration());
        assertEquals(2, second.task().iteration());
        registrations.release(first);
        assertTrue(second.isCurrent());
        second.registration().consumer().accept(decision("APPROVE"));
        done.get(10, TimeUnit.SECONDS);
    }

    @Test
    void nothingIsWokenAfterTheEnd() throws Exception {
        HumanWakeRegistrations.Handle step = listening("- ask: { " + LISTEN + " }");
        registrations.close();
        assertTrue(transportClosed);
        assertFalse(step.isCurrent());
        assertFalse(step.begin());
        assertEquals(List.of(), registrations.listening());
        assertInstanceOf(IllegalStateException.class, failure(instance("- ask: { " + LISTEN + " }").start()));
    }

    @Test
    void otherEventsGoToTheTransport() throws Exception {
        CompletableFuture<WorkflowModel> one = instance("- ask: { listen: { to: { one: { with: { type: other } } } } }").start();
        CompletableFuture<WorkflowModel> any = instance("- ask: { listen: { to: { any: [] } } }").start();
        assertEquals(transport, registrations.transport());
        CloudEvent other = CloudEventBuilder.v1().withId("2").withSource(URI.create("urn:x")).withType("other").build();
        await(() -> {
            transport.publish(other).join();
            return one.isDone() && any.isDone();
        });
        assertEquals(List.of(), registrations.listening());
    }
}
