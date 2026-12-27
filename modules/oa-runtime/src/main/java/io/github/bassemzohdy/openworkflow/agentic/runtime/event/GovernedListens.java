package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import com.fasterxml.jackson.databind.JsonNode;
import io.cloudevents.CloudEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxListenGroup;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.types.AnyEventConsumptionStrategy;
import io.serverlessworkflow.api.types.EventConsumptionStrategy;
import io.serverlessworkflow.api.types.EventFilter;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.ListenTo;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.events.AbstractTypeConsumer;
import io.serverlessworkflow.impl.events.EventConsumer;
import io.serverlessworkflow.impl.events.EventRegistration;
import io.serverlessworkflow.impl.events.EventRegistrationBuilder;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import io.serverlessworkflow.impl.events.TypeEventRegistrationBuilder;
import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * The engine's event consumer, in front of the configured transport. It keeps the listens that only the platform may
 * answer, so that no published event can wake one, whoever sent it:
 *
 * <ul>
 * <li>a listen for a human decision, which {@link HumanWakeDispatcher} answers with a recorded one;</li>
 * <li>a listen for events that an approved producer sends to this definition, which {@link EventDelivery} answers from the
 * inbox. The approval alone decides, not the tenant: in a tenant without an approved producer nothing answers it.</li>
 * </ul>
 *
 * <p>All other listens go to the transport.
 *
 * <p>A listen that could not be answered reliably is refused when it starts, which fails the step. The definition is not
 * known before that.
 */
public final class GovernedListens implements EventConsumer<EventRegistration, EventRegistrationBuilder> {

    private static final Duration SHORTEST_RESERVE = Duration.ofSeconds(1);

    private enum Answer { PERSON, PRODUCER, TRANSPORT }

    /** A filter for a type that some producer sends. Only with the definition is it known who answers. */
    private record Choice(EventRegistrationBuilder open, TypeEventRegistrationBuilder governed)
            implements EventRegistrationBuilder {
    }

    /** Reads filters as the engine's own consumers do. Nothing is ever registered with it. */
    private static final class FilterReader extends AbstractTypeConsumer {
        @Override
        protected void registerToAll(Consumer<CloudEvent> consumer) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected void unregisterFromAll() {
            throw new UnsupportedOperationException();
        }

        @Override
        protected void register(String topicName, Consumer<CloudEvent> consumer) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected void unregister(String topicName) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
            // Nothing is open.
        }
    }

    private final EventConsumer<EventRegistration, EventRegistrationBuilder> transport;
    private final ProducerBindings producers;
    private final Duration commitTimeout;
    private final FilterReader reader = new FilterReader();
    private final WaitingSteps forPeople;
    private final WaitingSteps forEvents;

    /**
     * @param events        the approved producers
     * @param limit         the most steps that wait for people, and the most that wait for events
     * @param commitTimeout how long a checkpoint can take at most
     */
    @SuppressWarnings("unchecked") // The engine gives each consumer only the builders and registrations it got from it.
    public GovernedListens(EventConsumer<?, ?> transport, EventIngressSettings events, int limit, Duration commitTimeout) {
        this.transport = (EventConsumer<EventRegistration, EventRegistrationBuilder>) Objects.requireNonNull(transport);
        this.producers = new ProducerBindings(events);
        this.commitTimeout = Objects.requireNonNull(commitTimeout);
        this.forPeople = new WaitingSteps("a human decision", limit, most -> commitTimeout);
        this.forEvents = new WaitingSteps("an external event", limit, this::reserveForEvents);
    }

    /**
     * People need long limits, so their steps can leave the longest checkpoint all its time. Events are often awaited for
     * seconds only. Their steps leave it the last tenth, and a checkpoint that takes longer than that is refused.
     */
    Duration reserveForEvents(Duration most) {
        Duration tenth = most.dividedBy(10);
        Duration enough = tenth.compareTo(SHORTEST_RESERVE) < 0 ? SHORTEST_RESERVE : tenth;
        return enough.compareTo(commitTimeout) < 0 ? enough : commitTimeout;
    }

    /** The steps that wait for a human decision. */
    public WaitingSteps forPeople() {
        return forPeople;
    }

    /** The steps that wait for events of approved producers. */
    public WaitingSteps forEvents() {
        return forEvents;
    }

    /** The consumer of all other events. */
    public EventConsumer<?, ?> transport() {
        return transport;
    }

    @Override
    public EventRegistrationBuilder listen(EventFilter filter, WorkflowApplication application) {
        String type = type(filter);
        if (HumanDecisionWake.TYPE.equals(type)) {
            return humanDecision(filter, application);
        }
        EventRegistrationBuilder open = transport.listen(filter, application);
        return type != null && producers.sends(type) ? new Choice(open, reader.listen(filter, application)) : open;
    }

    private static TypeEventRegistrationBuilder humanDecision(EventFilter filter, WorkflowApplication application) {
        JsonNode wanted = WorkflowFormat.JSON.mapper().valueToTree(filter);
        JsonNode with = wanted.path("with");
        boolean fromPlatform = with.path("source").asText().equals(HumanDecisionWake.SOURCE);
        if (wanted.size() != 1 || with.size() != (with.has("source") ? 2 : 1) || with.has("source") && !fromPlatform) {
            throw new IllegalArgumentException("a listen for a human decision can only name the event type "
                    + HumanDecisionWake.TYPE + " and the source " + HumanDecisionWake.SOURCE);
        }
        return new TypeEventRegistrationBuilder(HumanDecisionWake.TYPE,
                application.cloudEventPredicateFactory().build(application, filter.getWith()));
    }

    @Override
    public Collection<EventRegistrationBuilder> listenToAll(WorkflowApplication application) {
        return transport.listenToAll(application);
    }

    @Override
    public EventRegistration register(EventRegistrationBuilder builder, Consumer<CloudEvent> callback,
                                      WorkflowContext workflow, TaskContext task) {
        boolean human = builder instanceof TypeEventRegistrationBuilder own && HumanDecisionWake.TYPE.equals(own.type());
        if (workflow == null || task == null || !(task.task() instanceof ListenTask listen)) {
            if (human) {
                throw new IllegalArgumentException("a human decision cannot start a workflow");
            }
            return transport.register(open(builder), callback, workflow, task);
        }
        if (listen.getForeach() != null) { // The engine runs its steps for all events at the same time, and misses their failure.
            throw refused(task, "use foreach, because it is not reliable; put the listen and the steps for each event into a loop");
        }
        return switch (answer(workflow, task, listen)) {
            case TRANSPORT -> transport.register(open(builder), callback, workflow, task);
            case PERSON -> {
                if (listen.getListen().getTo().getOneEventConsumptionStrategy() == null) {
                    throw refused(task, "wait for a human decision: only a listen to one event can");
                }
                yield forPeople.register(registration((TypeEventRegistrationBuilder) builder, callback, workflow, task), 1);
            }
            case PRODUCER -> {
                requireSupported(task, listen);
                yield forEvents.register(registration(((Choice) builder).governed(), callback, workflow, task),
                        filters(listen.getListen().getTo()).size() + filters(until(listen.getListen().getTo())).size());
            }
        };
    }

    private static EventRegistrationBuilder open(EventRegistrationBuilder builder) {
        return builder instanceof Choice choice ? choice.open() : builder;
    }

    private static TypeEventRegistration registration(TypeEventRegistrationBuilder builder, Consumer<CloudEvent> callback,
                                                      WorkflowContext workflow, TaskContext task) {
        return new TypeEventRegistration(builder.type(), callback, builder.cePredicate(), builder.correlationPredicates(),
                workflow, task);
    }

    /** Who answers the listen. One that would need two of them is refused with its first filter. */
    private Answer answer(WorkflowContext workflow, TaskContext task, ListenTask listen) {
        var id = workflow.definition().id();
        String definition = id.namespace() + "/" + id.name();
        ListenTo to = listen.getListen().getTo();
        List<EventFilter> filters = filters(to);
        Set<Answer> answers = EnumSet.noneOf(Answer.class);
        filters.forEach(filter -> answers.add(answer(filter, definition)));
        if (filters.isEmpty()) {
            answers.add(Answer.TRANSPORT); // any event at all
        }
        filters(until(to)).forEach(filter -> answers.add(answer(filter, definition)));
        if (answers.size() > 1) {
            throw refused(task, "wait for events of an approved producer, or for a human decision, together with other "
                    + "events; use a step of its own for them");
        }
        return answers.iterator().next();
    }

    private Answer answer(EventFilter filter, String definition) {
        String type = type(filter);
        if (HumanDecisionWake.TYPE.equals(type)) {
            return Answer.PERSON;
        }
        return type != null && producers.sends(type, definition) ? Answer.PRODUCER : Answer.TRANSPORT;
    }

    private static void requireSupported(TaskContext task, ListenTask listen) {
        ListenTo to = listen.getListen().getTo();
        AnyEventConsumptionStrategy any = to.getAnyEventConsumptionStrategy();
        List<EventFilter> ending = filters(until(to));
        if (any != null && any.getUntil() != null && any.getUntil().getAnyEventUntilCondition() == null
                && (ending.isEmpty() || until(to).getAllEventConsumptionStrategy() != null)) {
            throw refused(task, "take events of an approved producer until any event at all comes, or until all of several have "
                    + "come; name the event that ends it, or several of which one does");
        }
        List<EventFilter> filters = Stream.concat(filters(to).stream(), ending.stream()).toList();
        if (filters.size() > InboxListenGroup.MAX_SLOTS) {
            throw refused(task, "wait for more than " + InboxListenGroup.MAX_SLOTS + " events");
        }
        if (to.getAllEventConsumptionStrategy() != null
                && filters.stream().map(GovernedListens::type).distinct().count() < filters.size()) {
            throw refused(task, "wait for all of several events with the same type, because one event could match twice; "
                    + "use parallel steps, or any with an until that counts them");
        }
        Set<JsonNode> different = new HashSet<>();
        if (!filters.stream().map(WorkflowFormat.JSON.mapper()::<JsonNode>valueToTree).allMatch(different::add)) {
            throw refused(task, "wait for the same event twice");
        }
        if (filters.stream().filter(filter -> filter.getCorrelate() != null)
                .flatMap(filter -> filter.getCorrelate().getAdditionalProperties().values().stream())
                .anyMatch(property -> property.getExpect() == null)) {
            throw refused(task, "correlate events of an approved producer without naming the value it expects");
        }
        if (!InboxWait.isRoute(task.taskName())) {
            throw refused(task, "wait for events of an approved producer: producers address the step by its name, which "
                    + "can have up to 96 letters, digits and the characters . _ : -");
        }
    }

    private static IllegalArgumentException refused(TaskContext task, String what) {
        return new IllegalArgumentException("step " + task.position().jsonPointer() + " cannot " + what);
    }

    /** The filters of the events that the listen takes, without those that end it. */
    private static List<EventFilter> filters(ListenTo to) {
        if (to.getOneEventConsumptionStrategy() != null) {
            return List.of(to.getOneEventConsumptionStrategy().getOne());
        }
        return to.getAllEventConsumptionStrategy() != null ? to.getAllEventConsumptionStrategy().getAll()
                : to.getAnyEventConsumptionStrategy().getAny();
    }

    private static EventConsumptionStrategy until(ListenTo to) {
        AnyEventConsumptionStrategy any = to.getAnyEventConsumptionStrategy();
        return any == null || any.getUntil() == null ? null : any.getUntil().getAnyEventUntilConsumed();
    }

    private static List<EventFilter> filters(EventConsumptionStrategy strategy) {
        if (strategy == null) {
            return List.of();
        }
        if (strategy.getOneEventConsumptionStrategy() != null) {
            return List.of(strategy.getOneEventConsumptionStrategy().getOne());
        }
        return strategy.getAllEventConsumptionStrategy() != null ? strategy.getAllEventConsumptionStrategy().getAll()
                : strategy.getAnyEventConsumptionStrategy().getAny();
    }

    private static String type(EventFilter filter) {
        return filter.getWith() == null ? null : filter.getWith().getType();
    }

    @Override
    public void unregister(EventRegistration registration) {
        Objects.requireNonNull(registration);
        if (registration instanceof WaitingStep.Registration own) {
            own.step().release();
        } else {
            transport.unregister(registration);
        }
    }

    @Override
    public void close() throws Exception {
        forPeople.close();
        forEvents.close();
        transport.close();
    }
}
