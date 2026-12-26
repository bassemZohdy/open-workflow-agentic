package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.Unremovable;
import io.serverlessworkflow.api.types.RetryLimit;
import io.serverlessworkflow.api.types.RetryPolicy;
import io.serverlessworkflow.api.types.TimeoutAfter;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.lifecycle.TaskCompletedEvent;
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
 * Lets a step change nothing in its workflow after its time limit, or after that of a group around it (docs/lifecycle.md,
 * section 9.16).
 *
 * <p>When the time is over, the engine goes on without the step, but it does not stop it. The result of the step would still
 * change the context of the workflow ({@code export}). It would be recorded, and a restarted workflow would go on behind the
 * step instead of where it was. And the next step of the group would start.
 *
 * <p>The engine waits for the answer of its listeners before it runs a step and after a step has ended, and this one never
 * answers for a step that is too late. For a call that would be after the {@code export}, so its result is held back before.
 * Nothing waits for such a step for long: the engine starts its own timer later than the time that counts here, and that
 * timer always ends the step or its group.
 */
@ApplicationScoped
@Unremovable
public class TimeLimitGuard implements WorkflowExecutionCompletableListener, WorkflowApplicationBuilderCustomizer {

    private static final Logger LOG = Logger.getLogger(TimeLimitGuard.class);
    private static final Duration FOREVER = Duration.ofDays(36_500);

    /** The steps with a time limit, as long as the engine still knows them. */
    private final Map<TaskContext, Limits> limited = new WeakHashMap<>();

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        builder.withCallableProxy(call -> (workflow, step, input) -> call.apply(workflow, step, input)
                .thenCompose(result -> end(workflow, step, result)));
    }

    /** Before all other listeners: they must not hear of a step that is too late. */
    @Override
    public int priority() {
        return 0;
    }

    @Override
    public CompletableFuture<?> onTaskStarted(TaskStartedEvent event) {
        return start(event.workflowContext(), event.taskContext());
    }

    @Override
    public CompletableFuture<?> onTaskRetried(TaskRetriedEvent event) {
        return start(event.workflowContext(), event.taskContext());
    }

    @Override
    public CompletableFuture<?> onTaskCompleted(TaskCompletedEvent event) {
        return end(event.workflowContext(), event.taskContext(), null);
    }

    private CompletableFuture<?> start(WorkflowContextData workflow, TaskContextData step) {
        long now = System.nanoTime();
        TaskContext over = outOfTime((TaskContext) step, now);
        if (over != null) {
            WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                    () -> LOG.infof("workflow %s: step %s does not start, because the time of %s is over", workflow.instanceData().id(),
                            step.position().jsonPointer(), over.position().jsonPointer()));
            return new CompletableFuture<>();
        }
        Limits limits = Limits.of((WorkflowContext) workflow, (TaskContext) step, now);
        if (limits != null) {
            synchronized (limited) {
                limited.put((TaskContext) step, limits);
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    private <T> CompletableFuture<T> end(WorkflowContextData workflow, TaskContextData step, T result) {
        TaskContext over = outOfTime((TaskContext) step, System.nanoTime());
        if (over != null) {
            WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                    () -> LOG.warnf("workflow %s: step %s has ended, but its result does not count, because the time of %s is over",
                            workflow.instanceData().id(), step.position().jsonPointer(), over.position().jsonPointer()));
            return new CompletableFuture<>();
        }
        return CompletableFuture.completedFuture(result);
    }

    /** Whether the engine goes on, or will do so at once, without this step. */
    public boolean isTooLate(TaskContext step) {
        return outOfTime(step, System.nanoTime()) != null;
    }

    /** The step, or the innermost group around it, if its time is over. Otherwise null. */
    private TaskContext outOfTime(TaskContext step, long now) {
        synchronized (limited) {
            TaskContext inner = null;
            for (TaskContext next = step; next != null; next = next.parent().orElse(null)) {
                Limits limits = limited.get(next);
                if (limits != null && limits.isOver(next, inner, now)) {
                    return next;
                }
                inner = next;
            }
            return null;
        }
    }

    /**
     * The limits of one run of a step. Those of a {@code retry} count for the steps inside the {@code try} only: the timers of
     * the engine for them stop when these steps have ended, so nothing would end a {@code try} that is held after that.
     *
     * @param end         when the time of the step is over, null without such a limit
     * @param endOfRetry  when the time of all attempts and of the {@code catch} is over, null without such a limit
     * @param attempt     how long one attempt of a {@code try} may take, null without such a limit
     */
    private record Limits(Long end, Long endOfRetry, Duration attempt, List<Attempt> attempts) {

        private record Attempt(WeakReference<Optional<TaskContext>> steps, long end) {
        }

        static Limits of(WorkflowContext workflow, TaskContext step, long now) {
            var application = workflow.definition().application();
            Long end = after(now, WorkflowUtils.getTaskTimeout(application, workflow.definition().workflow(), step.task())
                    .map(limit -> limit.apply(workflow, step, step.rawInput())).orElse(null));
            RetryLimit retry = step.task() instanceof TryTask task ? limit(workflow, task) : null;
            Long endOfRetry = retry == null ? null : after(now, value(workflow, step, retry.getDuration()));
            Duration attempt = retry == null || retry.getAttempt() == null ? null
                    : value(workflow, step, retry.getAttempt().getDuration());
            return end == null && endOfRetry == null && attempt == null ? null
                    : new Limits(end, endOfRetry, attempt, new ArrayList<>());
        }

        private static Long after(long now, Duration limit) {
            return limit == null ? null : now + (limit.compareTo(FOREVER) < 0 ? limit : FOREVER).toNanos();
        }

        private static boolean isOver(Long end, long now) {
            return end != null && now - end >= 0;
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

        /** @param inner the step directly inside {@code step} that is too late if this is true; null for {@code step} itself */
        boolean isOver(TaskContext step, TaskContext inner, long now) {
            return isOver(end, now) || inner != null && (isOver(endOfRetry, now)
                    || attempt != null && isTried(step, inner) && isOver(endOfAttempt(inner, now), now));
        }

        /** The steps of the catch do not count towards the time of an attempt. */
        private static boolean isTried(TaskContext around, TaskContext step) {
            return ((TryTask) around.task()).getTry().stream().anyMatch(item -> item.getTask().get() == step.task());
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
            long end = after(now, attempt);
            attempts.add(new Attempt(new WeakReference<>(step.parent()), end));
            return end;
        }
    }
}
