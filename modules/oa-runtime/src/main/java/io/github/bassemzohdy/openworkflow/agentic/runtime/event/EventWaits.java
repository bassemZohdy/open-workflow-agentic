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
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RegistryScan;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.quarkiverse.flow.internal.WorkflowApplicationReadyEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.serverlessworkflow.impl.WorkflowApplication;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * Connects running workflows with the events that approved producers send them (WP-107, docs/lifecycle.md, section 12). A step
 * that waits takes the events that match its filters from the inbox, in the order of their receipt, and has them delivered.
 * One that listens {@code until} another event comes takes each event as it arrives, and gets all of them with the last one.
 *
 * <p>One thread does this for the process, in passes: at once when a step begins to wait or this process receives an event,
 * and regularly for events that another replica received and for what has to be tried again. Nothing is lost with the process:
 * events are stored, and so is which step took them, and a restored workflow waits again.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class EventWaits {

    static final int BATCH = 1_000;
    /** The most steps that one pass gets to know, so that after a restart the events do not wait for all of them. */
    static final int OPENINGS = 100;
    /** How many events for one filter are read at once. */
    static final int PAGE = 32;
    /**
     * The most events that a step collects until another one comes. One checkpoint has to commit them all, and the engine stores
     * what identifies them again with each later step of the workflow.
     */
    static final int MOST_COLLECTED = 128;
    /** How often a step is tried again that a crashed process still owns. */
    static final Duration STEP_RETRY = Duration.ofSeconds(5);
    /** The same for all, because it belongs to the identity of a wait, and a step has to find its waits after a restart. */
    static final Duration LONGEST_WAIT = Duration.ofDays(30);
    /** The most warnings about definitions, so that no caller can fill the log. */
    private static final int WARNINGS = 1_000;

    private static final Logger LOG = Logger.getLogger(EventWaits.class);

    /** What this process knows about one waiting step. Only the thread of the passes uses it. */
    private static final class Step {
        private final WaitingStep waiting;
        private final Retry retry = new Retry();
        private String instance;
        /** Without those of the events that it collects. */
        private List<Filter> filters = List.of();
        /** Whether one event is enough, although there are several filters. */
        private boolean any;
        /** The filters of the events that it collects until one for {@link #filters} comes. Empty if it does not collect. */
        private List<Filter> collecting = List.of();
        /** What it has collected, by the order of receipt. */
        private final TreeMap<Long, EventDelivery.Answer> collected = new TreeMap<>();
        /** Whether it has all events that came before the one that ends the collection. */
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

        private Stream<Filter> open() {
            return any && filters.stream().anyMatch(filter -> filter.taken != null) ? Stream.empty()
                    : filters.stream().filter(filter -> filter.taken == null);
        }

        /** The filters for which something can still arrive. */
        private Stream<Filter> looking() {
            return hasAll ? open() : Stream.concat(open(), collecting.stream());
        }

        private boolean isComplete() {
            return known && open().findAny().isEmpty() && (collecting.isEmpty() || hasAll);
        }

        /** What is known about its events may be wrong now, for example because the database did not answer. */
        private void forget() {
            known = false;
            filters = List.of();
            collecting = List.of();
            collected.clear();
            hasAll = false;
        }
    }

    /** One filter of a step. */
    private static final class Filter {
        private final InboxWait wait;
        private final TypeEventRegistration registration;
        /** What earlier runs of the step took without effect. */
        private final Deque<Taken> earlier = new ArrayDeque<>();
        /** Up to which event it was compared with all that it could take. */
        private long seen;
        /** The newest event for it in the inbox. */
        private long newest;
        /** Its event, by the order of receipt. */
        private Long taken;

        private Filter(InboxWait wait, TypeEventRegistration registration) {
            this.wait = wait;
            this.registration = registration;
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
    private final Set<String> warned = new HashSet<>();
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

    void stop(@Observes ShutdownEvent ending) {
        if (!loop.stop()) {
            LOG.warn("an event was still being delivered at the end; the next start completes it");
        }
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
        for (WaitingStep one : listening) {
            Step step = steps.computeIfAbsent(one, Step::new);
            if (!one.isCurrent()) {
                leave(step);
            } else if (!step.known && step.isDue() && opened++ < OPENINGS) {
                open(step);
            }
            step.curious |= step.instance != null && told.contains(step.instance);
        }
        long begin = System.nanoTime();
        boolean regular = begin - nextLook >= 0;
        look(steps.values().stream().filter(step -> step.known && step.isDue() && (step.curious || regular)).toList());
        if (regular) {
            // With very many waiting steps this must not keep the database busy.
            Duration pause = Duration.ofNanos(10 * (System.nanoTime() - begin));
            nextLook = System.nanoTime() + (pause.compareTo(interval) < 0 ? interval : pause).toNanos();
        }
        steps.values().stream().filter(step -> step.isComplete() && step.isDue()).toList().forEach(this::deliver);
        return opened > OPENINGS || steps.values().stream().anyMatch(step -> step.curious && step.known && step.isDue())
                ? Optional.of(Duration.ZERO)
                : Stream.concat(Stream.of(Duration.ofNanos(nextLook - System.nanoTime())), steps.values().stream()
                        .filter(step -> !step.done && step.retry.failures() > 0).map(step -> step.retry.left()))
                        .min(Comparator.naturalOrder());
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
        if (!step.known && step.retry.failures() == 0 && step.waiting.isTooLate()) {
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
            List<Filter> filters = new ArrayList<>();
            // The engine registers the filters of the events that end a listen after the others.
            Stream.concat(listen.dataFilters().stream(), listen.stopFilters().stream()).forEach(digest -> {
                TypeEventRegistration registration = step.waiting.filters().get(filters.size());
                filters.add(new Filter(wait(listen.task(), route, registration.type(), digest), registration));
            });
            boolean collects = listen.stop() != InboxListenGroup.Stop.NONE;
            List<Filter> collecting = collects ? filters.subList(0, listen.dataFilters().size()) : List.of();
            List<Filter> ending = filters.subList(collecting.size(), filters.size());
            for (Taken event : taken.of(listen.task(), route)) {
                collecting.stream().filter(filter -> filter.wait.eventType().equals(event.message().type())
                        && toCollect(filter, event.message()).filterDigest().equals(event.filterDigest()))
                        .forEach(filter -> resumeCollecting(step, filter, event));
                ending.stream().filter(filter -> filter.wait.eventType().equals(event.message().type())
                        && filter.wait.filterDigest().equals(event.filterDigest())).forEach(filter -> resume(filter, event));
            }
            step.any = listen.strategy() == InboxListenGroup.Strategy.ANY; // Also of those that end the collection.
            step.instance = instance.get().id().value();
            step.filters = ending;
            step.collecting = collecting;
            step.known = true;
            step.curious = true;
            if (ending.stream().noneMatch(filter -> producers.reaches(filter.wait.tenant(), definition(filter.wait),
                    filter.wait.eventType(), route))) {
                warn(step, "unreachable " + instance.get().tenant(), "waits for events that no approved producer of its "
                        + "tenant sends to a step with this name" + (collects ? ", so its collection cannot end" : ""));
            }
        } catch (StoreUnavailableException down) {
            step.retry.postpone(Retry.FIRST);
            throw down;
        } catch (RuntimeException failed) {
            failed(step, "its events could not be looked up", failed);
        }
    }

    private static InboxWait wait(InboxTask listen, String route, String type, String filterDigest) {
        return new InboxWait(listen.tenant(), listen.instanceId(), listen.applicationId(), listen.engineInstanceId(),
                listen.namespace(), listen.definition(), listen.version(), listen.taskPosition(), listen.iteration(), route,
                type, filterDigest, LONGEST_WAIT);
    }

    /** A wait takes one event only, so each event that a step collects has a wait of its own. */
    private static InboxWait toCollect(Filter filter, InboxMessage message) {
        InboxWait all = filter.wait;
        String one = CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.inbox.collected-event.v1").text(all.filterDigest())
                .text(message.source()).text(message.eventId()).toBytes());
        return wait(all.task(), all.route(), all.eventType(), one);
    }

    /** For the log. The key of a wait is only a hash, which leads nobody to the workflow. */
    private static String place(InboxWait wait) {
        return "step " + wait.taskPosition() + " of workflow " + wait.instanceId().value() + " (" + definition(wait) + ")";
    }

    private static String definition(InboxWait wait) {
        return wait.namespace() + "/" + wait.definition();
    }

    private void resume(Filter filter, Taken event) {
        if (!event.waitKey().equals(filter.wait.key())) {
            filter.earlier.add(event);
        } else if (isApproved(filter, event.message())) {
            filter.taken = event.sequence(); // It matched when it was taken.
        } else {
            giveBack(filter.wait, event);
        }
    }

    private void resumeCollecting(Step step, Filter filter, Taken event) {
        InboxWait wait = toCollect(filter, event.message());
        if (!event.waitKey().equals(wait.key())) {
            filter.earlier.add(event);
        } else if (isApproved(filter, event.message())) {
            step.collected.put(event.sequence(), new EventDelivery.Answer(wait, filter.registration));
        } else {
            giveBack(wait, event);
        }
    }

    private void giveBack(InboxWait wait, Taken event) {
        WorkflowLog.about(wait.instanceId(), wait.taskPosition(),
                () -> LOG.warnf("%s gives event %d back to the inbox: its producer is no longer approved", place(wait),
                        event.sequence()));
        taken.giveBack(wait, event.message());
    }

    /** The approval can have been withdrawn since the event was received. */
    private boolean isApproved(Filter filter, InboxMessage message) {
        return producers.allow(message.tenant(), definition(filter.wait), message.source(), message.type(),
                message.correlationKey());
    }

    private void look(List<Step> curious) {
        List<Filter> batch = new ArrayList<>();
        for (Step step : curious) {
            // Never in two parts: a step that collects must not see an event without the one that ended the collection before.
            step.looking().forEach(batch::add);
            if (batch.size() >= BATCH) {
                look(batch);
            }
        }
        look(batch);
        curious.forEach(this::take);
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
            for (Match match : matches(step)) {
                if (!take(step, match)) {
                    return;
                }
                match.filter.taken = match.sequence;
            }
            if (!step.collecting.isEmpty() && !collect(step)) {
                return;
            }
            step.curious = step.looking().anyMatch(Filter::hasNews);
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
        Outcome outcome = match.earlier == null ? taken.take(match.occurrence, match.message) : taken.takeOver(match.occurrence, match.earlier);
        switch (outcome) {
            case TAKEN -> {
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

    /**
     * Takes the events that the step collects, as far as it is certain that none before them ends the collection. One that ends
     * it is therefore never collected. The inbox offers no event twice, so one that several filters accept counts once.
     *
     * @return false if the step has to wait
     */
    private boolean collect(Step step) {
        Optional<Long> end = step.filters.stream().map(filter -> filter.taken).filter(Objects::nonNull).min(Long::compare);
        if (end.isEmpty() && step.open().anyMatch(Filter::hasNews)) {
            return true; // The next pass goes on to look for the end.
        }
        boolean hasAll = true;
        for (Filter filter : step.collecting) {
            long last = Math.min(filter.newest, end.orElse(Long.MAX_VALUE) - 1);
            for (Taken event : List.copyOf(filter.earlier)) {
                if (event.sequence() <= last && !collect(step, filter, event.sequence(), event.message(), event)) {
                    return false;
                }
                filter.earlier.remove(event);
            }
            if (filter.seen < last) {
                List<JdbcEventInbox.Candidate> page = inbox.candidates(filter.wait, filter.seen, PAGE);
                for (JdbcEventInbox.Candidate event : page) {
                    if (event.sequence() > last) {
                        break;
                    }
                    if (!collect(step, filter, event.sequence(), event.message(), null)) {
                        return false;
                    }
                    filter.seen = event.sequence();
                }
                if (page.size() < PAGE || page.getLast().sequence() > last) {
                    filter.seen = last;
                }
            }
            hasAll &= filter.seen >= last;
        }
        step.hasAll = end.isPresent() && hasAll;
        return true;
    }

    /** Takes the event if the step collects it by this filter. */
    private boolean collect(Step step, Filter filter, long sequence, InboxMessage message, Taken earlier) {
        if (!accepts(filter, sequence, message)) {
            return true;
        }
        if (step.collected.size() >= MOST_COLLECTED) {
            warn(step, "full", "cannot collect more than " + MOST_COLLECTED + " events, so it does not go on");
            step.retry.postpone(EventDelivery.LEASE);
            return false;
        }
        InboxWait wait = toCollect(filter, message);
        if (!take(step, new Match(filter, wait, sequence, message, earlier))) {
            return false;
        }
        step.collected.put(sequence, new EventDelivery.Answer(wait, filter.registration));
        return true;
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
                return Optional.of(new Match(filter, filter.wait, event.sequence(), event.message(), event));
            }
        }
        if (filter.hasNews()) {
            List<JdbcEventInbox.Candidate> page = inbox.candidates(filter.wait, filter.seen, PAGE);
            for (JdbcEventInbox.Candidate event : page) {
                if (accepts(filter, event.sequence(), event.message())) {
                    return Optional.of(new Match(filter, filter.wait, event.sequence(), event.message(), null));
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
        List<EventDelivery.Answer> answers = new ArrayList<>(step.collected.values());
        step.filters.stream().filter(filter -> filter.taken != null)
                .sorted(Comparator.comparing(filter -> filter.taken)).limit(step.any ? 1 : Long.MAX_VALUE)
                .map(filter -> new EventDelivery.Answer(filter.wait, filter.registration)).forEach(answers::add);
        try {
            switch (delivery.deliver(step.waiting, answers)) {
                case DONE -> step.done = true;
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
