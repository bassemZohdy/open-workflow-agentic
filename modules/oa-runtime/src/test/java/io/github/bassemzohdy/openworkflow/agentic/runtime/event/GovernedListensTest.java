package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.cloudevents.CloudEvent;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.events.InMemoryEvents;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Who can answer a listen: a person, an approved producer, or whoever publishes an event. With the engine itself. */
class GovernedListensTest extends GovernedListensFixture {

    private static final String PAID = "{ with: { type: order.paid } }";
    private static final String SENT = "{ with: { type: order.sent } }";
    private static final String OTHER = "{ with: { type: other } }";
    private static final String DECISION = "{ with: { type: io.openworkflow.human.decision.v1 } }";

    private final CloudEvent paid = event("1", "urn:shop", "order.paid", "{\"order\":7}");
    private final CloudEvent sent = event("2", "urn:shop", "order.sent", "{\"order\":7}");

    @ParameterizedTest
    @ValueSource(strings = {
            "- ask: { listen: { to: { any: [ " + DECISION + ", " + OTHER + " ] } } }",
            "- ask: { listen: { to: { all: [ " + DECISION + ", " + OTHER + " ] } } }",
            "- ask: { listen: { to: { any: [ " + DECISION + " ] } } }",
            "- ask: { listen: { to: { any: [ " + OTHER + " ], until: { one: " + DECISION + " } } } }",
            "- ask: { " + PERSON + ", foreach: { item: event, do: [ { note: { set: { a: 1 } } } ] } }",
            "- hurry: { try: [ { ask: { " + PERSON + " } } ], catch: { retry: { limit: { duration: PT1M } } } }",
            "- hurry: { try: [ { ask: { " + PERSON + " } } ], catch: { retry: limited } }",
            "- hurry: { try: [ { deep: { do: [ { ask: { " + PERSON + " } } ] } } ], catch: { retry: limited } }",
    })
    void aStepThatCouldNotGetItsDecisionReliablyFailsAtOnce(String steps) throws Exception {
        assertInstanceOf(IllegalArgumentException.class, failure(instance(steps).start()));
        assertEquals(List.of(), people.listening());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "- ask: { " + PERSON + " }",
            "- ask: { listen: { to: { one: { with: { type: io.openworkflow.human.decision.v1, "
                    + "source: 'urn:openworkflow:human-decision' } } } } }",
            "- each: { for: { each: item, in: '${ [1] }' }, do: [ { ask: { " + PERSON + " } } ] }",
            "- both: { fork: { branches: [ { one: { do: [ { ask: { " + PERSON + " } } ] } } ] } }",
            "- again: { try: [ { ask: { " + PERSON + " } } ], catch: { retry: { limit: { attempt: { count: 3 } } } } }",
            "- shared: { call: ask }",
    })
    void aStepWaitsForAPersonAndNoPublishedEventCanAnswer(String steps) throws Exception {
        AtomicInteger begun = new AtomicInteger();
        people.onListen(begun::incrementAndGet);
        WorkflowInstance instance = instance(steps);
        CompletableFuture<WorkflowModel> done = instance.start();
        await(() -> begun.get() == 1);
        WaitingStep step = people.listening().getFirst();
        assertTrue(step.isCurrent());
        assertFalse(step.isTooLate());
        assertTrue(step.remaining().isEmpty(), "nothing limits its time");

        transport.publish(decision("APPROVE")).get(5, TimeUnit.SECONDS);
        assertEquals(WorkflowStatus.WAITING, instance.status());

        answer(step, 0, decision("APPROVE"));
        done.get(10, TimeUnit.SECONDS);
        assertFalse(step.isCurrent());
        assertEquals(List.of(), people.listening());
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
        String schedule = "schedule: { on: { one: " + DECISION + " } }";
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> definition("orders", schedule, "- go: { set: { a: 1 } }")).getMessage()
                .contains("cannot start a workflow"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "one: { with: { type: order.paid } }                                                               | 1",
            "one: { with: { type: order.paid, source: 'urn:shop' }, correlate: { a: { from: .a, expect: '1' } } } | 1",
            "any: [ { with: { type: order.paid } } ]                                                           | 1",
            "any: [ { with: { type: order.paid } }, { with: { type: order.sent } } ]                           | 2",
            "any: [ { with: { type: order.paid, subject: a } }, { with: { type: order.paid, subject: b } } ]   | 2",
            "any: [ { with: { type: order.paid } }, { with: { type: order.sent } } ], until: '${ length == 1 }' | 2",
    })
    void aStepWaitsForOneEventOfAnApprovedProducerAndNoPublishedEventCanAnswer(String to, int filters) throws Exception {
        AtomicInteger begun = new AtomicInteger();
        events.onListen(begun::incrementAndGet);
        WorkflowInstance instance = instance("- ask: { listen: { to: { " + to + " } } }");
        CompletableFuture<WorkflowModel> done = instance.start();
        await(() -> begun.get() == 1);
        WaitingStep step = events.listening().getFirst();
        assertEquals(filters, step.filters().size(), "the step is seen with all its filters");
        assertTrue(step.isCurrent());

        transport.publish(paid).get(5, TimeUnit.SECONDS);
        transport.publish(sent).get(5, TimeUnit.SECONDS);
        assertEquals(WorkflowStatus.WAITING, instance.status());

        CloudEvent answer = step.filters().getLast().type().equals("order.paid") ? paid : sent;
        answer(step, filters - 1, answer);
        done.get(10, TimeUnit.SECONDS);
        assertEquals(List.of(Map.of("order", 7)), instance.output().asCollection().stream()
                .map(model -> (Object) model.asMap().orElseThrow()).toList());
        assertFalse(step.isCurrent());
        assertEquals(1, begun.get());
        assertEquals(List.of(), events.listening());
    }

    @Test
    void aStepWaitsForAllEventsOfApprovedProducers() throws Exception {
        WorkflowInstance instance = instance("- ask: { listen: { to: { all: [ " + PAID + ", " + SENT + " ] }, read: envelope } }");
        CompletableFuture<WorkflowModel> done = instance.start();
        await(() -> events.listening().size() == 1);
        WaitingStep step = events.listening().getFirst();
        assertEquals(List.of("order.paid", "order.sent"), step.filters().stream().map(filter -> filter.type()).toList());

        answer(step, 1, sent);
        assertFalse(done.isDone());
        assertTrue(step.isCurrent());
        answer(step, 0, paid);
        done.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("2", "1"), instance.output().asCollection().stream()
                .map(model -> model.asMap().orElseThrow().get("id").toString()).toList(), "in the order of the answers");
        assertFalse(step.isCurrent());
        assertEquals(List.of(), events.listening());
    }

    /** Producers address the step by this name. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "- ask: { listen: { to: { one: { with: { type: order.paid } } } } }                                | ask",
            "- each: { for: { each: i, in: '${ [1] }' }, do: [ { ask: { listen: { to: { one: { with: { type: order.paid } } } } } } ] } | ask",
            "- outer: { do: [ { ask: { listen: { to: { one: { with: { type: order.paid } } } } } } ] }         | ask",
    })
    void theStepIsKnownByItsName(String steps, String name) throws Exception {
        assertEquals(name, waiting(events, steps).task().taskName());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "- ask: { listen: { to: { any: [ PAID, OTHER ] } } }                       | together with other events",
            "- ask: { listen: { to: { all: [ OTHER, PAID ] } } }                       | together with other events",
            "- ask: { listen: { to: { any: [ PAID, DECISION ] } } }                    | together with other events",
            "- ask: { listen: { to: { any: [ PAID ], until: { one: OTHER } } } }       | together with other events",
            "- ask: { listen: { to: { any: [ OTHER ], until: { any: [ PAID ] } } } }   | together with other events",
            "- ask: { listen: { to: { any: [ PAID ], until: { all: [ SENT ] } } } }    | until all of several",
            "- ask: { listen: { to: { one: PAID } }, foreach: { do: [ { a: { set: { b: 1 } } } ] } } | into a loop",
            "- ask: { listen: { to: { any: [ OTHER ] } }, foreach: { do: [ { a: { set: { b: 1 } } } ] } } | into a loop",
            "- ask: { listen: { to: { any: [ PAID ], until: { any: [ ] } } } }         | until any event at all",
            "- ask: { listen: { to: { any: [ PAID, SENT ], until: { one: PAID } } } }  | the same event twice",
            "- ask: { listen: { to: { any: [ PAID, SENT, PAID ] } } }                  | the same event twice",
            "- ask: { listen: { to: { all: [ { with: { type: order.paid, subject: a } }, PAID ] } } } | the same type",
            "- ask: { listen: { to: { one: { with: { type: order.paid }, correlate: { a: { from: .a } } } } } } | the value it expects",
            "- 'ask them': { listen: { to: { one: PAID } } }                           | address the step by its name",
            "- hurry: { try: [ { ask: { listen: { to: { one: PAID } } } } ], catch: { retry: limited } } | in a try that limits",
    })
    void aStepThatCouldNotGetItsEventsReliablyFailsAtOnce(String steps, String reason) throws Exception {
        steps = steps.replace("PAID", PAID).replace("SENT", SENT).replace("OTHER", OTHER).replace("DECISION", DECISION);
        Throwable failure = failure(instance(steps).start());
        assertInstanceOf(IllegalArgumentException.class, failure);
        assertTrue(failure.getMessage().contains(reason), failure.getMessage());
        assertEquals(List.of(), events.listening());
        assertEquals(List.of(), people.listening());
    }

    @Test
    void aStepWaitsForAtMost128Events() throws Exception {
        assertEquals(128, waiting(events, "- ask: { listen: { to: { any: [ " + filters(128) + " ] } } }").filters().size());
        Throwable failure = failure(definition("orders-129", "", "- ask: { listen: { to: { any: [ " + filters(129) + " ] } } }")
                .instance(Map.of()).start());
        assertInstanceOf(IllegalArgumentException.class, failure);
        assertTrue(failure.getMessage().contains("more than 128 events"), failure.getMessage());
    }

    private static String filters(int count) {
        return IntStream.range(0, count).mapToObj(i -> "{ with: { type: order.paid, subject: 'order " + i + "' } }")
                .collect(Collectors.joining(", "));
    }

    /** The approval names the definition, so the same type can still be used freely in others. */
    @Test
    void anEventThatNoProducerSendsToThisDefinitionGoesToTheTransport() throws Exception {
        String listen = "- ask: { listen: { to: { one: { with: { type: order.lost } } } } }";
        WorkflowInstance here = instance(listen);
        WorkflowInstance there = definition("elsewhere", "", listen).instance(Map.of());
        WorkflowInstance other = definition("other", "", listen.replace("lost", "paid")).instance(Map.of());
        CompletableFuture<WorkflowModel> hereDone = here.start();
        CompletableFuture<WorkflowModel> otherDone = other.start();
        there.start();
        await(() -> events.listening().size() == 1);
        await(() -> {
            transport.publish(event("3", "urn:x", "order.lost", "{}")).join();
            transport.publish(paid).join();
            return hereDone.isDone() && otherDone.isDone();
        });
        assertEquals(WorkflowStatus.WAITING, there.status());
        assertEquals(there.id(), events.listening().getFirst().workflow().instance().id());
    }

    @Test
    void otherEventsGoToTheTransport() throws Exception {
        CompletableFuture<WorkflowModel> one = instance("- ask: { listen: { to: { one: " + OTHER + " } } }").start();
        CompletableFuture<WorkflowModel> any = definition("anything", "", "- ask: { listen: { to: { any: [] } } }")
                .instance(Map.of()).start();
        assertEquals(transport, listens.transport());
        CloudEvent other = event("4", "urn:x", "other", "{}");
        await(() -> {
            transport.publish(other).join();
            return one.isDone() && any.isDone();
        });
        assertEquals(List.of(), people.listening());
        assertEquals(List.of(), events.listening());
    }

    /** Such a start is not delivered from the inbox yet, but the definition stays usable. */
    @Test
    void anEventThatStartsAWorkflowGoesToTheTransport() throws Exception {
        WorkflowDefinition definition = definition("orders", "schedule: { on: { one: " + PAID + " } }",
                "- go: { set: { a: 1 } }");
        await(() -> {
            transport.publish(paid).join();
            return !definition.scheduledInstances().isEmpty();
        });
    }

    /** People need long limits; events are often awaited for seconds. */
    @Test
    void aStepThatWaitsForAnEventNeedsLessTimeForItsCheckpoint() throws Exception {
        var slow = new GovernedListens(new InMemoryEvents(), producers(SHOP), 2, Duration.ofSeconds(30));
        assertEquals(Duration.ofSeconds(1), slow.reserveForEvents(Duration.ofMillis(500)));
        assertEquals(Duration.ofSeconds(1), slow.reserveForEvents(Duration.ofSeconds(10)));
        assertEquals(Duration.ofSeconds(6), slow.reserveForEvents(Duration.ofMinutes(1)));
        assertEquals(Duration.ofSeconds(30), slow.reserveForEvents(Duration.ofHours(1)));
        try (var patient = application(slow)) {
            definition(patient, "orders", "", """
                    - both:
                        fork:
                          branches:
                            - event: { do: [ { ask: { listen: { to: { one: %s } }, timeout: { after: PT1M } } } ] }
                            - person: { do: [ { ask: { listen: { to: { one: %s } }, timeout: { after: PT1M } } } ] }
                    """.formatted(PAID, DECISION)).instance(Map.of()).start();
            await(() -> slow.forEvents().listening().size() == 1 && slow.forPeople().listening().size() == 1);
            Duration event = slow.forEvents().listening().getFirst().remaining().orElseThrow();
            Duration person = slow.forPeople().listening().getFirst().remaining().orElseThrow();
            assertEquals(54 - 30, event.minus(person).toSeconds(), 5, event + " and " + person);
        }
    }
}
