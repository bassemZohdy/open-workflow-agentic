package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.serverlessworkflow.api.types.RetryLimit;
import io.serverlessworkflow.api.types.RetryPolicy;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import io.serverlessworkflow.impl.executors.TaskExecutorHelper;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * The steps of this process that wait for the platform, and which of them is being woken now. {@link GovernedListens} fills
 * it. Finding a step here gives nobody permission to wake it.
 */
public final class WaitingSteps {

    /** The most steps that one process holds. */
    public static final int MOST = 100_000;

    private static final Duration FOREVER = Duration.ofDays(36_500);

    record Key(String application, String engine, String namespace, String definition, String version, String position,
               int iteration) {
    }

    private final String answer;
    private final int limit;
    private final UnaryOperator<Duration> reserve;
    private final Map<TaskContext, WaitingStep> beginning = new IdentityHashMap<>();
    private final Map<Key, WaitingStep> listening = new HashMap<>();
    private final Map<Key, WaitingStep> invoking = new HashMap<>();
    private volatile Runnable listener = () -> { };
    private boolean closed;

    /**
     * @param answer  what the steps wait for, as messages name it
     * @param reserve for a time limit, how long before its end a step can be woken for the last time. The checkpoint must
     *                be over before the engine gives the listen up, or the workflow would take both ways.
     */
    WaitingSteps(String answer, int limit, UnaryOperator<Duration> reserve) {
        if (limit < 1 || limit > MOST) {
            throw new IllegalArgumentException("invalid limit of waiting steps");
        }
        this.answer = Objects.requireNonNull(answer);
        this.limit = limit;
        this.reserve = Objects.requireNonNull(reserve);
    }

    /** Calls {@code listener} whenever a step begins to wait. It runs on the engine's thread, so it must return at once. */
    public void onListen(Runnable listener) {
        this.listener = Objects.requireNonNull(listener);
    }

    /** All steps that the engine lets wait now, also those that can no longer be woken. */
    public synchronized List<WaitingStep> listening() {
        return List.copyOf(listening.values());
    }

    /** Forgets a step for good. The engine itself keeps the listen of one that timed out, and would let it complete. */
    public synchronized void release(WaitingStep step) {
        listening.remove(step.key(), step);
    }

    /**
     * Holds one filter of a listen. The engine registers all filters of a step one after the other, on one thread, and the
     * step waits when it has {@code all} of them.
     *
     * @throws RuntimeException the step cannot wait here, which fails it
     */
    WaitingStep.Registration register(TypeEventRegistration filter, int all) {
        WaitingStep step;
        synchronized (this) {
            step = beginning.remove(filter.task());
        }
        if (step == null) {
            requireNoLimitOutside(filter.workflow(), filter.task());
            step = new WaitingStep(this, key(filter.workflow(), filter.task()), filter.workflow(), filter.task(),
                    limit(filter.workflow(), filter.task()));
        }
        WaitingStep.Registration registration = step.add(filter);
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("the application has ended");
            }
            if (step.filters().size() < all) {
                beginning.put(filter.task(), step);
                return registration;
            }
            if (listening.containsKey(step.key()) || invoking.containsKey(step.key())) {
                throw new IllegalStateException("this step already waits for " + answer + ", or is being woken");
            }
            if (listening.size() >= limit) {
                throw new IllegalStateException("too many steps wait for " + answer);
            }
            listening.put(step.key(), step);
        }
        listener.run();
        return registration;
    }

    /** The engine would leave such a step without telling anyone. */
    private void requireNoLimitOutside(WorkflowContext workflow, TaskContext task) {
        for (Optional<TaskContext> around = task.parent(); around.isPresent(); around = around.get().parent()) {
            if (around.get().task() instanceof TryTask attempt && limitsTime(workflow, attempt)) {
                throw new IllegalArgumentException("step " + task.position().jsonPointer() + " cannot wait for " + answer
                        + " in a try that limits the time of its attempts; use the timeout of the step");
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
     * Null without a time limit. The engine gives a step up by its own timeout and by those of the steps around it. It starts
     * each timer later than the time used here.
     */
    private WaitingStep.Limit limit(WorkflowContext workflow, TaskContext listen) {
        Duration wake = null;
        Duration end = null;
        for (TaskContext step = listen; step != null; step = step.parent().orElse(null)) {
            var timeout = WorkflowUtils.getTaskTimeout(workflow.definition().application(),
                    workflow.definition().workflow(), step.task());
            if (timeout.isPresent()) {
                Duration most = shorter(timeout.get().apply(workflow, step, step.rawInput()), FOREVER);
                Duration left = most.minus(Duration.between(step.startedAt(), Instant.now()));
                Duration leftToWake = left.minus(reserve.apply(most));
                end = end == null ? left : shorter(end, left);
                wake = wake == null ? leftToWake : shorter(wake, leftToWake);
            }
        }
        long now = System.nanoTime();
        return end == null ? null : new WaitingStep.Limit(now + wake.toNanos(), now + end.toNanos());
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) < 0 ? one : other;
    }

    private static Key key(WorkflowContext workflow, TaskContext task) {
        var id = workflow.definition().id();
        return new Key(workflow.definition().application().id(), workflow.instanceData().id(), id.namespace(), id.name(),
                id.version(), task.position().jsonPointer(), task.iteration());
    }

    synchronized boolean isCurrent(WaitingStep step) {
        return listening.get(step.key()) == step && TaskExecutorHelper.isActive(step.workflow()) && !step.isTooLate();
    }

    synchronized boolean begin(WaitingStep step) {
        return isCurrent(step) && invoking.putIfAbsent(step.key(), step) == null;
    }

    synchronized void end(WaitingStep step) {
        invoking.remove(step.key(), step);
    }

    synchronized void close() {
        closed = true;
        beginning.clear();
        listening.clear();
    }
}
