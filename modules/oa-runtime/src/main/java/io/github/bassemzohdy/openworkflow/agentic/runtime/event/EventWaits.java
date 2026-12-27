package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxListenGroup;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxMessage;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTask;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.TakenEvents.Outcome;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.TakenEvents.Taken;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.OrderlyStop;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RegistryScan;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.quarkiverse.flow.internal.WorkflowApplicationReadyEvent;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowModelCollection;
import io.serverlessworkflow.impl.WorkflowPredicate;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * Connects running workflows with the events that approved producers send them (WP-107, docs/lifecycle.md, section 12). A step
 * that waits takes the events that match its filters from the inbox, in the order of their receipt, and has them delivered.
 * One that listens {@code until} something takes each event as it arrives, and gets all of them with the last one.
 *
 * <p>The process does this in passes, for several workflows at a time: at once when a step begins to wait or this process receives an event,
 * and regularly for events that another replica received and for what has to be tried again. Nothing is lost with the process:
 * events are stored, and so is which step took them, and a restored workflow waits again.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class EventWaits {

    static final int BATCH = 1_000;
    /** So many workflows are served at a time. Each needs a connection to the database for it. */
    static final int WORKFLOWS = 4;
    /** The most steps that one pass gets to know, so that after a restart the events do not wait for all of them. */
    static final int OPENINGS = 100;
    /** How many events for one filter are read at once. */
    static final int PAGE = 32;
    /**
     * The most events that a step collects until something ends the collection. One checkpoint has to commit them all, and
     * the engine stores what identifies them again with each later step of the workflow.
     */
    static final int MOST_COLLECTED = 128;
    /** How often a step is tried again that a crashed process still owns. */
    static final Duration STEP_RETRY = Duration.ofSeconds(5);
    /** The same for all, because it belongs to the identity of a wait, and a step has to find its waits after a restart. */
    static final Duration LONGEST_WAIT = Duration.ofDays(30);
    /** The most warnings about definitions, so that no caller can fill the log. */
    private static final int WARNINGS = 1_000;

    private static final Logger LOG = Logger.getLogger(EventWaits.class);

    /** What this process knows about one waiting step. Only one thread at a time uses it. */
    private static final class Step {
        private final WaitingStep waiting;
        private final Retry retry = new Retry();
        private String instance;
        /** Those of events that end a collection come first, because such an event is no part of it. */
        private List<Filter> filters = List.of();
        /** Whether one event is enough, although there are several filters. */
        private boolean any;
        /** What it has collected, by the order of receipt. Null if it does not collect. */
        private TreeMap<Long, EventDelivery.Answer> collected;
        /** Whether what it has collected is all. Null if an event tells that. */
        private Predicate<InboxMessage> until;
        /** Whether nothing more belongs to the collection. */
        private boolean hasAll;
        private boolean known;
        /** Whether something may have arrived that the step did not look at. */
        private boolean curious;
        private boolean done;

        private Step(WaitingStep waiting) {
            this.waiting = waiting;
        }

        private boolean isDue() {
            return !done && retry.isDue();
        }

        /** The filters for which something can still arrive. */
        private Stream<Filter> open() {
            if (collected != null) {
                return hasAll ? Stream.empty() : filters.stream();
            }
            return any && filters.stream().anyMatch(filter -> filter.taken != null) ? Stream.empty()
                    : filters.stream().filter(filter -> filter.taken == null);
        }

        private boolean isComplete() {
            return known && open().findAny().isEmpty();
        }

        /** What is known about its events may be wrong now, for example because the database did not answer. */
        private void forget() {
            known = false;
            filters = List.of();
            collected = null;
            until = null;
            hasAll = false;
        }
    }

    /** One filter of a step. */
    private static final class Filter {
        private final InboxWait wait;
        private final TypeEventRegistration registration;
        /** Whether it takes more than one event. */
        private final boolean collects;
        /** What earlier runs of the step took without effect. */
        private final Deque<Taken> earlier = new ArrayDeque<>();
        /** Up to which event it was compared with all that it could take. */
        private long seen;
        /** The newest event for it in the inbox. */
        private long newest;
        /** Its event, by the order of receipt. */
        private Long taken;

        private Filter(InboxWait wait, TypeEventRegistration registration, boolean collects) {
            this.wait = wait;
            this.registration = registration;
            this.collects = collects;
        }

        /** The wait that takes this event. A wait takes one only, so each event that a step collects has one of its own. */
        private InboxWait occurrence(InboxMessage message) {
            if (!collects) {
                return wait;
            }
            String one = CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.inbox.collected-event.v1")
                    .text(wait.filterDigest()).text(message.source()).text(message.eventId()).toBytes());
            return newWait(wait.task(), wait.route(), wait.eventType(), one);
        }

        private boolean hasNews() {
            return newest > seen;
        }
    }

    /**
     * An event that a filter accepts.
     *
     * @param occurrence the wait that takes it
     * @param earlier    null if no run of the step has taken it
     */
    private record Match(Filter filter, InboxWait occurrence, long sequence, InboxMessage message, Taken earlier) {
    }

    private final TakenEvents taken;
    private final JdbcEventInbox inbox;
    private final EventDelivery delivery;
    private final EventDeliveryTelemetry telemetry;
    private final RegistryScan registry;
    private final InstanceStore instances;
    private final ListenGroupSnapshots listens;
    private final ProducerBindings producers;
    private final Duration interval;
    private final Instance<WorkflowApplication> application;
    private final WaitingLoop loop;
    private final Map<WaitingStep, Step> steps = new HashMap<>();
    private final Set<String> received = ConcurrentHashMap.newKeySet();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private final ExecutorService workers;
    private volatile WaitingSteps waiting;
    private long nextLook = System.nanoTime();

    @Inject
    public EventWaits(TakenEvents taken, JdbcEventInbox inbox, EventDelivery delivery, EventDeliveryTelemetry telemetry,
                      RegistryScan registry, InstanceStore instances, ListenGroupSnapshots listens,
                      EventIngressSettings settings, Instance<WorkflowApplication> application) {
        this.taken = Objects.requireNonNull(taken, "taken");
        this.inbox = Objects.requireNonNull(inbox, "inbox");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.instances = Objects.requireNonNull(instances, "instances");
        this.listens = Objects.requireNonNull(listens, "listens");
        this.producers = new ProducerBindings(settings);
        this.interval = settings.deliveryInterval();
        this.application = Objects.requireNonNull(application, "application");
        this.loop = new WaitingLoop("event-waits", "deliver events to the workflows that wait for them", interval, this::pass);
        this.workers = Executors.newFixedThreadPool(WORKFLOWS,
                Thread.ofPlatform().name("event-delivery-", 1).daemon().factory());
    }

    /** Restored workflows begin to wait only after this event. */
    void start(@Observes WorkflowApplicationReadyEvent ready) {
        if (waiting != null) {
            return;
        }
        if (!(application.get().eventConsumer() instanceof GovernedListens governed)) {
            LOG.error("another component replaced the event consumer of the engine; no workflow can wait for received events");
            return;
        }
        waiting = governed.forEvents();
        loop.start(waiting);
    }

    /** While a checkpoint can still be recorded, see {@link OrderlyStop}. */
    void stop(@Observes ShutdownDelayInitiatedEvent ending) {
        if (!loop.stop()) {
            LOG.warn("an event was still being delivered at the end; the next start completes it");
        }
        workers.shutdown();
    }

    /** An event for this instance is in the inbox now. Returns at once and never fails, so every thread can call it. */
    void received(Ulid instance) {
        if (waiting != null) {
            received.add(instance.value());
            loop.look();
        }
    }

    /** @return when to look again, if that is before the next regular pass */
    private Optional<Duration> pass() {
        Set<String> told = told();
        List<WaitingStep> listening = waiting.listening();
        steps.keySet().retainAll(new HashSet<>(listening));
        int opened = 0;
        List<Step> opening = new ArrayList<>();
        for (WaitingStep one : listening) {
            Step step = steps.computeIfAbsent(one, Step::new);
            if (!one.isCurrent()) {
                leave(step);
            } else if (!step.known && step.isDue() && opened++ < OPENINGS) {
                opening.add(step);
            }
        }
        together(opening, this::open);
        steps.values().forEach(step -> step.curious |= step.instance != null && told.contains(step.instance));
        long begin = System.nanoTime();
        boolean regular = begin - nextLook >= 0;
        List<Step> curious = steps.values().stream().filter(step -> step.known && step.isDue() && (step.curious || regular)).toList();
        look(curious);
        if (regular) {
            // With very many waiting steps this must not keep the database busy. What it finds does not count: the more events
            // there are, the later they would come.
            Duration pause = Duration.ofNanos(10 * (System.nanoTime() - begin));
            nextLook = System.nanoTime() + (pause.compareTo(interval) < 0 ? interval : pause).toNanos();
        }
        together(curious, this::take);
        together(steps.values().stream().filter(step -> step.isComplete() && step.isDue()).toList(), this::deliver);
        return opened > OPENINGS || steps.values().stream().anyMatch(step -> step.curious && step.known && step.isDue())
                ? Optional.of(Duration.ZERO)
                : Stream.concat(Stream.of(Duration.ofNanos(nextLook - System.nanoTime())), steps.values().stream()
                        .filter(step -> !step.done && step.retry.failures() > 0).map(step -> step.retry.left()))
                        .min(Comparator.naturalOrder());
    }

    /**
     * Does this for all steps, several at a time, but only one of a workflow. Returns when all are done.
     *
     * @throws RuntimeException the first one that {@code work} threw. What had not begun by then was left out.
     */
    private void together(List<Step> all, Consumer<Step> work) {
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        List<Callable<Void>> workflows = all.stream().collect(Collectors.groupingBy(step -> step.waiting.workflow().instanceData().id()))
                .values().stream().<Callable<Void>>map(ofOne -> () -> {
                    for (Step step : ofOne) {
                        if (failure.get() == null) {
                            try {
                                work.accept(step);
                            } catch (RuntimeException failed) {
                                failure.compareAndSet(null, failed);
                            }
                        }
                    }
                    return null;
                }).toList();
        try {
            for (Future<Void> done : workers.invokeAll(workflows)) {
                done.get();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException broken) {
            throw new IllegalStateException(broken.getCause());
        }
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    /** The instances that got events since the last pass. */
    private Set<String> told() {
        Set<String> told = Set.copyOf(received);
        received.removeAll(told); // Whoever adds one of them again stored its event before.
        return told;
    }

    /** The engine left the step, or will do so before an event could be delivered. The next run of the step can take over. */
    private void leave(Step step) {
        waiting.release(step.waiting);
        steps.remove(step.waiting);
        if (!step.known && step.retry.failures() == 0 && step.waiting.neverHadTime()) {
            warn(step, "short", "gave up before it could get an event: a step that waits for received events needs a time "
                    + "limit well above one second");
        }
    }

    /** Finds out what the step waits for, and which events it, or an earlier run of it, took already. */
    private void open(Step step) {
        try {
            var workflow = step.waiting.workflow();
            Optional<InstanceRecord> instance = registry.byEngineInstanceId(workflow.instanceData().id())
                    .flatMap(found -> instances.find(found.tenant(), Ulid.parse(found.id())));
            if (instance.isEmpty()) {
                notYet(step, "the registry does not know this workflow instance");
                return;
            }
            InboxListenGroup listen = listens.prepare(instance.get(), workflow, step.waiting.task(), Map.of()).group();
            String route = step.waiting.task().taskName();
            boolean collects = listen.stop() != InboxListenGroup.Stop.NONE;
            List<Filter> filters = new ArrayList<>();
            // The engine registers the filters of the events that end a listen after the others.
            for (String digest : listen.dataFilters()) {
                filters.add(filter(step, listen, filters.size(), digest, collects));
            }
            List<Filter> ending = new ArrayList<>();
            for (String digest : listen.stopFilters()) {
                ending.add(filter(step, listen, filters.size() + ending.size(), digest, false));
            }
            filters.addAll(0, ending);
            step.any = listen.strategy() == InboxListenGroup.Strategy.ANY;
            step.filters = filters;
            if (collects) {
                step.collected = new TreeMap<>();
                step.until = listen.stop() == InboxListenGroup.Stop.EXPRESSION ? condition(step.waiting) : null;
            }
            for (Taken event : taken.of(listen.task(), route)) {
                filters.stream().filter(filter -> filter.wait.eventType().equals(event.message().type())
                        && filter.occurrence(event.message()).filterDigest().equals(event.filterDigest()))
                        .forEach(filter -> resume(step, filter, event));
            }
            step.instance = instance.get().id().value();
            step.known = true;
            step.curious = true;
            List<Filter> needed = ending.isEmpty() ? filters : ending;
            if (needed.stream().noneMatch(filter -> producers.reaches(filter.wait.tenant(), definition(filter.wait),
                    filter.wait.eventType(), route))) {
                warn(step, "unreachable " + instance.get().tenant(), "waits for events that no approved producer of its "
                        + "tenant sends to a step with this name" + (!ending.isEmpty() ? ", so its collection cannot end" : ""));
            }
        } catch (StoreUnavailableException down) {
            step.retry.postpone(Retry.FIRST);
            throw down;
        } catch (RuntimeException failed) {
            failed(step, "its events could not be looked up", failed);
        }
    }

    private static InboxWait newWait(InboxTask listen, String route, String type, String filterDigest) {
        return new InboxWait(listen.tenant(), listen.instanceId(), listen.applicationId(), listen.engineInstanceId(),
                listen.namespace(), listen.definition(), listen.version(), listen.taskPosition(), listen.iteration(), route,
                type, filterDigest, LONGEST_WAIT);
    }

    private static Filter filter(Step step, InboxListenGroup listen, int number, String digest, boolean collects) {
        TypeEventRegistration registration = step.waiting.filters().get(number);
        return new Filter(newWait(listen.task(), step.waiting.task().taskName(), registration.type(), digest), registration,
                collects);
    }

    /** Evaluates the condition as the engine will do it when it gets the events: after each one, on all up to it. */
    private static Predicate<InboxMessage> condition(WaitingStep step) {
        WorkflowApplication engine = step.workflow().definition().application();
        ListenTask listen = (ListenTask) step.task().task();
        WorkflowPredicate condition = WorkflowUtils.buildPredicate(engine, listen.getListen().getTo()
                .getAnyEventConsumptionStrategy().getUntil().getAnyEventUntilCondition());
        WorkflowModelCollection events = engine.modelFactory().createCollection();
        return message -> {
            try {
                events.add(EventFilters.read(step.workflow(), step.task(), StoredCloudEventDecoder.decode(message)));
                return condition.test(step.workflow(), step.task(), events);
            } catch (RuntimeException failed) {
                // Not its message, which can quote the events.
                throw new IllegalStateException("the condition that ends the collection failed: "
                        + failed.getClass().getSimpleName());
            }
        };
    }

    /** For the log. The key of a wait is only a hash, which leads nobody to the workflow. */
    private static String place(InboxWait wait) {
        return "step " + wait.taskPosition() + " of workflow " + wait.instanceId().value() + " (" + definition(wait) + ")";
    }

    private static String definition(InboxWait wait) {
        return wait.namespace() + "/" + wait.definition();
    }

    private void resume(Step step, Filter filter, Taken event) {
        InboxWait wait = filter.occurrence(event.message());
        if (!event.waitKey().equals(wait.key())) {
            filter.earlier.add(event);
        } else if (isApproved(filter, event.message())) {
            took(step, new Match(filter, wait, event.sequence(), event.message(), null)); // It matched when it was taken.
        } else {
            WorkflowLog.about(wait.instanceId(), wait.taskPosition(),
                    () -> LOG.warnf("%s gives event %d back to the inbox: its producer is no longer approved", place(wait),
                            event.sequence()));
            taken.giveBack(wait, event.message());
        }
    }

    private static void took(Step step, Match match) {
        if (!match.filter.collects) {
            match.filter.taken = match.sequence;
            step.hasAll = true;
        } else if (!step.hasAll) {
            step.collected.put(match.sequence, new EventDelivery.Answer(match.occurrence, match.filter.registration));
            step.hasAll = step.until != null && step.until.test(match.message);
        }
    }

    /** The approval can have been withdrawn since the event was received. */
    private boolean isApproved(Filter filter, InboxMessage message) {
        return producers.allow(message.tenant(), definition(filter.wait), message.source(), message.type(),
                message.correlationKey());
    }

    private void look(List<Step> curious) {
        List<Filter> batch = new ArrayList<>();
        for (Step step : curious) {
            // Never in two parts: the step must not see an event without one for another filter that came before.
            step.open().forEach(batch::add);
            if (batch.size() >= BATCH) {
                look(batch);
            }
        }
        look(batch);
    }

    private void look(Collection<Filter> batch) {
        List<Filter> filters = List.copyOf(batch);
        long[] newest = taken.newest(filters.stream().map(filter -> filter.wait).toList());
        for (int i = 0; i < newest.length; i++) {
            filters.get(i).newest = newest[i];
        }
        batch.clear();
    }

    /** Takes what has arrived for the step. */
    private void take(Step step) {
        if (step.isComplete()) {
            step.curious = false;
            return;
        }
        step.curious = true;
        try {
            int taken = 0;
            List<Match> matches = matches(step);
            while (!matches.isEmpty() && taken < PAGE) {
                for (Match match : matches) {
                    if (!take(step, match)) {
                        return;
                    }
                    taken++;
                }
                matches = step.collected == null ? List.of() : matches(step);
            }
            step.curious = step.open().anyMatch(Filter::hasNews);
            step.retry.reset();
        } catch (StoreUnavailableException down) {
            step.forget();
            step.retry.postpone(Retry.FIRST);
            throw down;
        } catch (RuntimeException failed) {
            step.forget();
            failed(step, "it could not take an event", failed);
        }
    }

    /** @return false if the step has to wait; it knows then when to go on */
    private boolean take(Step step, Match match) {
        if (match.filter.collects && step.collected.size() >= MOST_COLLECTED) {
            warn(step, "full", "cannot collect more than " + MOST_COLLECTED + " events, so it does not go on");
            step.retry.postpone(EventDelivery.LEASE);
            return false;
        }
        Outcome outcome = match.earlier == null ? taken.take(match.occurrence, match.message)
                : taken.takeOver(match.occurrence, match.earlier);
        switch (outcome) {
            case TAKEN -> {
                match.filter.earlier.remove(match.earlier);
                if (step.until != null && !step.collected.isEmpty() && match.sequence < step.collected.lastKey()) {
                    step.forget(); // The condition depends on the order. The step begins again with all that it has.
                    step.retry.postpone(Retry.FIRST);
                    return false;
                }
                took(step, match);
                return true;
            }
            case NOT_NOW -> notYet(step, "the workflow does not run now");
            case GONE -> {
                step.forget();
                notYet(step, "somebody else took its event");
            }
        }
        return false;
    }

    /** One event for each filter that has one, or only the one that was received first, if one is enough for the step. */
    private List<Match> matches(Step step) {
        List<Match> matches = step.open().map(this::find).flatMap(Optional::stream).toList();
        if (!step.any || matches.isEmpty()) {
            return matches;
        }
        Set<Filter> matched = matches.stream().map(Match::filter).collect(Collectors.toSet());
        boolean anEarlierOneCanFollow = step.open().anyMatch(filter -> filter.hasNews() && !matched.contains(filter));
        return anEarlierOneCanFollow ? List.of() : List.of(Collections.min(matches, Comparator.comparing(Match::sequence)));
    }

    /** The first event that the filter accepts, unless there are so many others that the next pass has to go on. */
    private Optional<Match> find(Filter filter) {
        for (; !filter.earlier.isEmpty(); filter.earlier.remove()) {
            Taken event = filter.earlier.element();
            if (accepts(filter, event.sequence(), event.message())) {
                return Optional.of(new Match(filter, filter.occurrence(event.message()), event.sequence(), event.message(), event));
            }
        }
        if (filter.hasNews()) {
            List<JdbcEventInbox.Candidate> page = inbox.candidates(filter.wait, filter.seen, PAGE);
            for (JdbcEventInbox.Candidate event : page) {
                if (event.sequence() > filter.newest) {
                    // It came after all filters of the step were looked up. The one that ends the collection comes first, and may
                    // not know it yet.
                    filter.seen = filter.newest;
                    return Optional.empty();
                }
                if (accepts(filter, event.sequence(), event.message())) {
                    return Optional.of(new Match(filter, filter.occurrence(event.message()), event.sequence(), event.message(), null));
                }
                filter.seen = event.sequence();
            }
            if (page.size() < PAGE) {
                filter.seen = Math.max(filter.seen, filter.newest); // The others are taken already.
            }
        }
        return Optional.empty();
    }

    private boolean accepts(Filter filter, long sequence, InboxMessage message) {
        if (!isApproved(filter, message)) {
            return false;
        }
        try {
            return EventFilters.accepts(filter.registration, StoredCloudEventDecoder.decode(message));
        } catch (RuntimeException unusable) {
            // Not its message, which can quote the event.
            WorkflowLog.about(filter.wait.instanceId(), filter.wait.taskPosition(),
                    () -> LOG.warnf("%s cannot read event %d of the inbox, and leaves it there: %s", place(filter.wait), sequence,
                            unusable.getClass().getSimpleName()));
            telemetry.unusable();
            return false;
        }
    }

    private void deliver(Step step) {
        // For "any" there is a second one only if two processes ran this workflow, and each of them took one.
        List<EventDelivery.Answer> answers = new ArrayList<>(step.collected == null ? List.of() : step.collected.values());
        step.filters.stream().filter(filter -> filter.taken != null)
                .sorted(Comparator.comparing(filter -> filter.taken)).limit(step.any ? 1 : Long.MAX_VALUE)
                .map(filter -> new EventDelivery.Answer(filter.wait, filter.registration)).forEach(answers::add);
        try {
            switch (delivery.deliver(step.waiting, answers)) {
                case DONE -> {
                    step.done = true;
                    if (step.until != null && step.waiting.isCurrent()) {
                        warn(step, "condition", "does not go on, because its condition did not give the same result again");
                    }
                }
                case WORKFLOW_HELD -> notYet(step, "the workflow may not go on now");
                case STEP_HELD -> {
                    LOG.debugf("%s is still owned by an earlier attempt to deliver its events", step.waiting);
                    step.retry.postpone(STEP_RETRY);
                }
            }
        } catch (RuntimeException failed) {
            step.forget();
            failed(step, "its events could not be delivered", failed);
        }
    }

    /** Something that usually passes soon, for example while the instance is still being started. */
    private void notYet(Step step, String reason) {
        step.retry.postpone(Retry.FIRST);
        if (step.retry.failures() >= 4 && step.retry.isToBeLogged()) {
            WorkflowLog.aboutEngine(step.waiting.workflow().instanceData().id(), step.waiting.task().position().jsonPointer(),
                    () -> LOG.warnf("%s still waits for events without effect: %s", step.waiting, reason));
        }
    }

    private void failed(Step step, String what, RuntimeException failed) {
        step.retry.postpone(EventDelivery.LEASE);
        if (step.retry.isToBeLogged()) {
            WorkflowLog.aboutEngine(step.waiting.workflow().instanceData().id(), step.waiting.task().position().jsonPointer(),
                    () -> LOG.warnf(failed, "%s: %s; trying again", step.waiting, what));
        }
    }

    /** Something that is wrong with a step of a definition, not only with one workflow. It is logged once. */
    private void warn(Step step, String subject, String what) {
        if (warned.size() < WARNINGS && warned.add(subject + " " + step.waiting.place())) {
            WorkflowLog.aboutEngine(step.waiting.workflow().instanceData().id(), step.waiting.task().position().jsonPointer(),
                    () -> LOG.warnf("%s %s", step.waiting, what));
        }
    }
}
