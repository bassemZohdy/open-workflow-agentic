package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import com.fasterxml.jackson.databind.JsonNode;
import io.cloudevents.CloudEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.types.EventFilter;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.RetryLimit;
import io.serverlessworkflow.api.types.RetryPolicy;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.events.EventConsumer;
import io.serverlessworkflow.impl.events.EventRegistration;
import io.serverlessworkflow.impl.events.EventRegistrationBuilder;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import io.serverlessworkflow.impl.events.TypeEventRegistrationBuilder;
import io.serverlessworkflow.impl.executors.TaskExecutorHelper;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The engine's event consumer, in front of the configured transport. It keeps every listen for a human decision to itself,
 * so that no published event can wake one, whoever sent it. Only {@link HumanWakeDispatcher} does that, with a recorded
 * decision. All other listens go to the transport.
 *
 * <p>What it holds is local to this process: after a restart the engine listens again. Finding a listen here gives nobody
 * permission to wake it.
 *
 * <p>A listen that cannot be woken reliably is refused when it starts, which fails the step. It must wait for one event with
 * the literal type (and source) of a human decision, and no {@code try} around it may limit the time: the engine would
 * leave such a listen without telling anyone.
 */
public final class HumanWakeRegistrations implements EventConsumer<EventRegistration, EventRegistrationBuilder> {

    /** The most listens that one process holds. */
    public static final int MAX_LISTENS = 100_000;

    private static final Duration FOREVER = Duration.ofDays(36_500);

    private record Key(String application, String engine, String namespace, String definition, String version,
                       String position, int iteration) {
    }

    private final EventConsumer<EventRegistration, EventRegistrationBuilder> transport;
    private final int limit;
    private final Duration reserve;
    private final Map<Key, Handle> listening = new HashMap<>();
    private final Map<EventRegistration, Handle> byRegistration = new IdentityHashMap<>();
    private final Map<Key, Handle> invoking = new HashMap<>();
    private volatile Runnable listener = () -> { };
    private boolean closed;

    /**
     * @param reserve how long before its time limit a listen can be woken for the last time. The checkpoint must be over
     *                before the engine gives the listen up, or the workflow would take both ways.
     */
    @SuppressWarnings("unchecked") // The engine gives each consumer only the builders and registrations it got from it.
    public HumanWakeRegistrations(EventConsumer<?, ?> transport, int limit, Duration reserve) {
        this.transport = (EventConsumer<EventRegistration, EventRegistrationBuilder>) Objects.requireNonNull(transport);
        if (limit < 1 || limit > MAX_LISTENS) {
            throw new IllegalArgumentException("invalid human registration limit");
        }
        this.limit = limit;
        this.reserve = Objects.requireNonNull(reserve);
    }

    /** The consumer of all other events. */
    public EventConsumer<?, ?> transport() {
        return transport;
    }

    @Override
    public EventRegistrationBuilder listen(EventFilter filter, WorkflowApplication application) {
        if (filter.getWith() == null || !HumanDecisionWake.TYPE.equals(filter.getWith().getType())) {
            return transport.listen(filter, application);
        }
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
        if (!(builder instanceof TypeEventRegistrationBuilder human) || !HumanDecisionWake.TYPE.equals(human.type())) {
            return transport.register(builder, callback, workflow, task);
        }
        if (workflow == null || task == null) {
            throw new IllegalArgumentException("a human decision cannot start a workflow");
        }
        requireSupported(workflow, task);
        var registration = new TypeEventRegistration(human.type(), callback, human.cePredicate(),
                human.correlationPredicates(), workflow, task);
        Handle handle = new Handle(this, key(workflow, task), registration, end(workflow, task));
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("the application has ended");
            }
            if (listening.containsKey(handle.key) || invoking.containsKey(handle.key)) {
                throw new IllegalStateException("this step already waits for a human decision, or is being woken");
            }
            if (listening.size() >= limit) {
                throw new IllegalStateException("too many steps wait for a human decision");
            }
            listening.put(handle.key, handle);
            byRegistration.put(registration, handle);
        }
        listener.run();
        return registration;
    }

    private static void requireSupported(WorkflowContext workflow, TaskContext task) {
        if (!(task.task() instanceof ListenTask listen) || listen.getForeach() != null
                || listen.getListen().getTo().getOneEventConsumptionStrategy() == null) {
            throw new IllegalArgumentException("step " + task.position().jsonPointer()
                    + " cannot wait for a human decision: only a listen to one event without foreach can");
        }
        for (Optional<TaskContext> around = task.parent(); around.isPresent(); around = around.get().parent()) {
            if (around.get().task() instanceof TryTask attempt && limitsTime(workflow, attempt)) {
                throw new IllegalArgumentException("step " + task.position().jsonPointer() + " cannot wait for a human "
                        + "decision in a try that limits the time of its attempts; use the timeout of the step");
            }
        }
    }

    private static boolean limitsTime(WorkflowContext workflow, TryTask attempt) {
        var retry = attempt.getCatch().getRetry();
        if (retry == null) {
            return false;
        }
        RetryPolicy policy = retry.getRetryPolicyDefinition() != null ? retry.getRetryPolicyDefinition()
                : workflow.definition().workflow().getUse().getRetries().getAdditionalProperties()
                        .get(retry.getRetryPolicyReference());
        RetryLimit limit = policy.getLimit();
        return limit != null && (limit.getDuration() != null
                || limit.getAttempt() != null && limit.getAttempt().getDuration() != null);
    }

    /**
     * The {@link System#nanoTime} until which the listen can be woken, or null without a time limit. The engine gives a step
     * up by its own timeout and by those of the steps around it. It starts each timer later than the time used here.
     */
    private Long end(WorkflowContext workflow, TaskContext listen) {
        Duration left = null;
        for (TaskContext step = listen; step != null; step = step.parent().orElse(null)) {
            var timeout = WorkflowUtils.getTaskTimeout(workflow.definition().application(),
                    workflow.definition().workflow(), step.task());
            if (timeout.isPresent()) {
                Duration most = timeout.get().apply(workflow, step, step.rawInput());
                Duration now = shorter(most, FOREVER).minus(Duration.between(step.startedAt(), Instant.now()));
                left = left == null ? now : shorter(left, now);
            }
        }
        return left == null ? null : System.nanoTime() + left.minus(reserve).toNanos();
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }

    @Override
    public void unregister(EventRegistration registration) {
        Objects.requireNonNull(registration);
        if (registration instanceof TypeEventRegistration human && HumanDecisionWake.TYPE.equals(human.type())) {
            synchronized (this) {
                Handle handle = byRegistration.get(registration);
                if (handle != null) {
                    release(handle);
                }
            }
        } else {
            transport.unregister(registration);
        }
    }

    /** Calls {@code listener} whenever a step begins to wait. It runs on the engine's thread, so it must return at once. */
    public void onListen(Runnable listener) {
        this.listener = Objects.requireNonNull(listener);
    }

    /** All listens that the engine holds now, also those that can no longer be woken. */
    public synchronized List<Handle> listening() {
        return List.copyOf(listening.values());
    }

    /** Forgets a listen for good. The engine itself keeps one whose step timed out, and would let it complete. */
    public synchronized void release(Handle handle) {
        listening.remove(handle.key, handle);
        byRegistration.remove(handle.registration, handle);
    }

    private synchronized boolean isCurrent(Handle handle) {
        return listening.get(handle.key) == handle && TaskExecutorHelper.isActive(handle.workflow())
                && !handle.isTooLate();
    }

    private synchronized boolean begin(Handle handle) {
        return isCurrent(handle) && invoking.putIfAbsent(handle.key, handle) == null;
    }

    private synchronized void end(Handle handle) {
        invoking.remove(handle.key, handle);
    }

    private static Key key(WorkflowContext workflow, TaskContext task) {
        var id = workflow.definition().id();
        return new Key(workflow.definition().application().id(), workflow.instanceData().id(), id.namespace(), id.name(),
                id.version(), task.position().jsonPointer(), task.iteration());
    }

    /** One listen for a human decision. Holding it is not a lease or an authorization. */
    public static final class Handle {
        private final HumanWakeRegistrations owner;
        private final Key key;
        private final TypeEventRegistration registration;
        private final Long end;

        private Handle(HumanWakeRegistrations owner, Key key, TypeEventRegistration registration, Long end) {
            this.owner = owner;
            this.key = key;
            this.registration = registration;
            this.end = end;
        }

        public WorkflowContext workflow() {
            return registration.workflow();
        }

        public TaskContext task() {
            return registration.task();
        }

        /** Whether the engine still waits here, and it is not too late to wake it. */
        public boolean isCurrent() {
            return owner.isCurrent(this);
        }

        /** For how long it can still be woken; empty if neither the listen nor a step around it has a time limit. */
        public Optional<Duration> remaining() {
            return end == null ? Optional.empty() : Optional.of(Duration.ofNanos(end - System.nanoTime()));
        }

        /** Whether its time limit leaves no time to wake it. The workflow goes on without a decision, or soon will. */
        public boolean isTooLate() {
            return end != null && end - System.nanoTime() < 0;
        }

        TypeEventRegistration registration() {
            return registration;
        }

        /** True for the one caller that may run the callback now. It must call {@link #end()} afterwards. */
        boolean begin() {
            return owner.begin(this);
        }

        void end() {
            owner.end(this);
        }

        @Override
        public String toString() {
            return key.position + " #" + key.iteration + " of " + key.namespace + "/" + key.definition + " " + key.version
                    + " (engine instance " + key.engine + ")";
        }
    }

    @Override
    public void close() throws Exception {
        synchronized (this) {
            closed = true;
            listening.clear();
            byRegistration.clear();
        }
        transport.close();
    }
}
