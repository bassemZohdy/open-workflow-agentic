package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.cloudevents.CloudEvent;
import io.cloudevents.core.builder.CloudEventBuilder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.TimeLimitGuard;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.events.InMemoryEvents;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;

/** The engine itself, with the event consumer of the platform. Its workflows are {@code test/orders} unless named. */
abstract class GovernedListensFixture {

    static final Duration COMMIT_TIMEOUT = Duration.ofMillis(500);
    static final String PERSON = "listen: { to: { one: { with: { type: io.openworkflow.human.decision.v1 } } } }";
    static final Producer SHOP = new Producer("acme", "urn:shop", Set.of("order.paid", "order.sent"), Set.of("test/orders"),
            Set.of("ask"));

    record Producer(String tenant, String source, Set<String> types, Set<String> definitions, Set<String> correlations)
            implements EventIngressSettings.Producer {
        @Override
        public SubjectKind kind() {
            return SubjectKind.SERVICE;
        }

        @Override
        public String subject() {
            return "shop";
        }
    }

    static EventIngressSettings producers(Producer... producers) {
        return new EventIngressSettings() {
            @Override
            public Duration retention() {
                return Duration.ofHours(1);
            }

            @Override
            public String policyFolder() {
                return "policy/events";
            }

            @Override
            public Duration deliveryInterval() {
                return Duration.ofSeconds(2);
            }

            @Override
            public Map<String, Start> starts() {
                return Map.of();
            }

            @Override
            public Map<String, EventIngressSettings.Producer> producers() {
                return List.of(producers).stream().collect(java.util.stream.Collectors.toMap(
                        producer -> "p" + producer.hashCode(), producer -> producer));
            }
        };
    }

    volatile Runnable otherStepLeft = () -> { };
    volatile boolean transportClosed;
    final InMemoryEvents transport = new InMemoryEvents() {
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
    final GovernedListens listens = new GovernedListens(transport, producers(SHOP,
            new Producer("acme", "urn:shop", Set.of("order.lost"), Set.of("test/elsewhere"), Set.of("ask")),
            new Producer("acme", "urn:shop", Set.of("order.paid"), Set.of("test/orders-129"), Set.of("ask"))),
            2, COMMIT_TIMEOUT);
    final WaitingSteps people = listens.forPeople();
    final WaitingSteps events = listens.forEvents();
    final WorkflowApplication application = application(listens);

    @AfterEach
    void close() {
        application.close();
    }

    static WorkflowApplication application(GovernedListens listens) {
        return WorkflowApplication.builder().withEventConsumer(listens).withListener(new TimeLimitGuard())
                .disableLifeCycleCEPublishing()
                .disableStatusChangePublishing().build();
    }

    WorkflowDefinition definition(String name, String more, String steps) throws Exception {
        return definition(application, name, more, steps);
    }

    static WorkflowDefinition definition(WorkflowApplication application, String name, String more, String steps)
            throws Exception {
        String document = "document: { dsl: '1.0.0', namespace: test, name: " + name + ", version: '1.0.0' }\n" + more
                + "\ndo:\n" + steps.indent(2);
        return application.workflowDefinition(WorkflowReader.readWorkflowFromString(document, WorkflowFormat.YAML));
    }

    WorkflowInstance instance(String steps) throws Exception {
        return definition("orders", "use: { retries: { limited: { limit: { attempt: { duration: PT1M } } } }, functions: { "
                + "ask: { " + PERSON + " } } }", steps).instance(Map.of("order", 7));
    }

    static void await(BooleanSupplier condition) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < limit, "timed out");
            TimeUnit.MILLISECONDS.sleep(2);
        }
    }

    /** Starts a workflow and returns the step in which it then waits. */
    WaitingStep waiting(WaitingSteps where, String steps) throws Exception {
        instance(steps).start();
        await(() -> where.listening().size() == 1);
        return where.listening().getFirst();
    }

    static CloudEvent decision(String outcome) {
        return event("1", HumanDecisionWake.SOURCE, HumanDecisionWake.TYPE, "{\"outcome\":\"" + outcome + "\"}");
    }

    static CloudEvent event(String id, String source, String type, String data) {
        return CloudEventBuilder.v1().withId(id).withSource(URI.create(source)).withType(type)
                .withData("application/json", data.getBytes()).build();
    }

    static void answer(WaitingStep step, int filter, CloudEvent event) {
        step.filters().get(filter).consumer().accept(event);
    }

    static Throwable failure(CompletableFuture<WorkflowModel> done) {
        Throwable failure = assertThrows(ExecutionException.class, () -> done.get(10, TimeUnit.SECONDS));
        while (failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }
}
