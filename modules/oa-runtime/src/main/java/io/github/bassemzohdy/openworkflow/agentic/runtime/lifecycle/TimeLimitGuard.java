package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.api.types.RetryLimit;
import io.serverlessworkflow.api.types.RetryPolicy;
import io.serverlessworkflow.api.types.TimeoutAfter;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.lifecycle.TaskRetriedEvent;
import io.serverlessworkflow.impl.lifecycle.TaskStartedEvent;
import io.serverlessworkflow.impl.lifecycle.WorkflowExecutionCompletableListener;
import jakarta.enterprise.context.ApplicationScoped;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import org.jboss.logging.Logger;

/**
 * Keeps the steps inside a group from starting after the time limit of the group (docs/lifecycle.md, section 9.16).
 *
 * <p>When a group is out of time, the engine goes on without it, but it does not stop the group: whenever an inner step ends,
 * the next one starts. The engine runs no step before its listeners have answered, and this one never answers for a step
 * whose group is out of time. Nothing waits for such a step for long: the engine starts its own timer later than the time
 * that counts here, and that timer always ends the group.
 */
@ApplicationScoped
@Unremovable
public class TimeLimitGuard implements WorkflowExecutionCompletableListener {

    private static final Logger LOG = Logger.getLogger(TimeLimitGuard.class);
    private static final Duration FOREVER = Duration.ofDays(36_500);

    /** The steps that limit the time of the steps inside them, as long as the engine still knows them. */
    private final Map<TaskContext, Limits> groups = new WeakHashMap<>();

    /** Before all other listeners: they must not hear of a step that does not start. */
    @Override
    public int priority() {
        return 0;
    }

    @Override
    public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
        return inTime(event.workflowContext(), event.taskContext());
    }

    @Override
    public CompletableFuture<?> onTaskRetried(TaskRetriedEvent event) {
        return inTime(event.workflowContext(), event.taskContext());
    }

    private CompletableFuture<?> inTime(WorkflowContextData workflow, TaskContextData step) {
        long now = System.nanoTime();
        TaskContext group = outOfTime((TaskContext) step, now);
        if (group != null) {
            LOG.infof("workflow %s: step %s does not start, because the time of %s is over", workflow.instanceData().id(),
                    step.position().jsonPointer(), group.position().jsonPointer());
            return new CompletableFuture<>();
        }
        Limits limits = Limits.of((WorkflowContext) workflow, (TaskContext) step, now);
        if (limits != null) {
            synchronized (groups) {
                groups.put((TaskContext) step, limits);
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    /** The innermost group around the step whose time is over, or null. */
    private TaskContext outOfTime(TaskContext step, long now) {
        synchronized (groups) {
            for (TaskContext inner = step; inner.parent().isPresent(); inner = inner.parent().get()) {
                TaskContext group = inner.parent().get();
                Limits limits = groups.get(group);
                if (limits != null && limits.isOver(group, inner, now)) {
                    return group;
                }
            }
            return null;
        }
    }

    /**
     * The limits of one run of a step.
     *
     * @param end      when the time of the step is over, null without such a limit
     * @param attempt  how long one attempt of a {@code try} may take, null without such a limit
     */
    private record Limits(Long end, Duration attempt, List<Attempt> attempts) {

        private record Attempt(WeakReference<Optional<TaskContext>> steps, long end) {
        }

        static Limits of(WorkflowContext workflow, TaskContext step, long now) {
            var application = workflow.definition().application();
            Duration all = WorkflowUtils.getTaskTimeout(application, workflow.definition().workflow(), step.task())
                    .map(limit -> limit.apply(workflow, step, step.rawInput())).orElse(null);
            Duration attempt = null;
            RetryLimit retry = step.task() instanceof TryTask task ? limit(workflow, task) : null;
            if (retry != null) {
                all = shorter(all, value(workflow, step, retry.getDuration()));
                attempt = retry.getAttempt() == null ? null : value(workflow, step, retry.getAttempt().getDuration());
            }
            return all == null && attempt == null ? null
                    : new Limits(all == null ? null : now + shorter(all, FOREVER).toNanos(), attempt, new ArrayList<>());
        }

        /** For the limits of a {@code try}, the engine takes less than a millisecond as "no limit". */
        private static Duration value(WorkflowContext workflow, TaskContext step, TimeoutAfter limit) {
            if (limit == null) {
                return null;
            }
            Duration value = WorkflowUtils.fromTimeoutAfter(workflow.definition().application(), limit)
                    .apply(workflow, step, step.rawInput());
            return value.toMillis() > 0 ? value : null;
        }

        private static Duration shorter(Duration one, Duration other) {
            return one == null || other != null && other.compareTo(one) < 0 ? other : one;
        }

        private static RetryLimit limit(WorkflowContext workflow, TryTask attempt) {
            var retry = attempt.getCatch().getRetry();
            if (retry == null) {
                return null;
            }
            RetryPolicy policy = retry.getRetryPolicyDefinition() != null ? retry.getRetryPolicyDefinition()
                    : workflow.definition().workflow().getUse().getRetries().getAdditionalProperties()
                            .get(retry.getRetryPolicyReference());
            return policy.getLimit();
        }

        /** Whether {@code step}, which is directly inside {@code group}, is too late. */
        boolean isOver(TaskContext group, TaskContext step, long now) {
            return end != null && now - end >= 0
                    || attempt != null && isTried(group, step) && now - endOfAttempt(step, now) >= 0;
        }

        /** The steps of the catch do not count towards the time of an attempt. */
        private static boolean isTried(TaskContext group, TaskContext step) {
            return ((TryTask) group.task()).getTry().stream().anyMatch(item -> item.getTask().get() == step.task());
        }

        /**
         * The engine hands one {@link Optional} from step to step within an attempt, and a new one to the next attempt.
         * Nothing else tells apart the steps of two attempts that run at the same time, so this compares the identity of
         * that object.
         */
        private long endOfAttempt(TaskContext step, long now) {
            attempts.removeIf(attempt -> attempt.steps().get() == null);
            for (Attempt attempt : attempts) {
                if (attempt.steps().get() == step.parent()) {
                    return attempt.end();
                }
            }
            long end = now + shorter(attempt, FOREVER).toNanos();
            attempts.add(new Attempt(new WeakReference<>(step.parent()), end));
            return end;
        }
    }
}
