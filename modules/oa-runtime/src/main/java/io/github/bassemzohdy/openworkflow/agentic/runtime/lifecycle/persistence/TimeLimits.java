package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.WorkflowValueResolver;
import io.serverlessworkflow.impl.executors.AbstractTaskExecutor.AbstractTaskExecutorBuilder;
import io.serverlessworkflow.impl.executors.TaskExecutorBuilder;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

/**
 * When the time of each running step is over: its {@code timeout}, and for a {@code try} the time of all its attempts. The
 * timer of the engine, {@code TimeLimitGuard} and the waits for events all use the same end.
 *
 * <p>The engine alone begins the time again after a restart. Here a limit of more than {@link #AT_LEAST} keeps its end, which
 * is recorded ({@code task.time_limit}, V77_29) before the step begins. A shorter one begins again: a call that a restart
 * interrupted is made again, and needs its time for that.
 */
public final class TimeLimits {

    /** After a restart a step has at least this time, unless it only waits for an event and nobody can answer in time any more. */
    public static final Duration AT_LEAST = Duration.ofMinutes(1);
    private static final Duration FOREVER = Duration.ofDays(36_500);

    /** What is limited. The names are stored. */
    public enum Kind {
        /** The step, by its {@code timeout}. */
        STEP,
        /** All attempts of a {@code try}, and what handles their failures, by {@code retry.limit.duration}. */
        RETRY
    }

    /**
     * @param limit    the whole time, as the definition has it
     * @param time     when it is over
     * @param nanoTime the same on the clock that nobody can set
     * @param kept     whether a restart does not change the end
     */
    public record End(Duration limit, Instant time, long nanoTime, boolean kept) {

        public boolean isOver(long now) {
            return now - nanoTime >= 0;
        }

        /** Rounded up to milliseconds, so that a timer of the engine does not end before. */
        public Duration left() {
            return Duration.ofMillis(Math.max(0, Math.ceilDiv(nanoTime - System.nanoTime(), 1_000_000L)));
        }
    }

    private static final Map<TaskContext, Map<Kind, End>> ENDS = new WeakHashMap<>();
    private static final Field TIMEOUT = timeout();

    private TimeLimits() {
    }

    /** The end of the step's own {@code timeout}. It is the same whoever asks first, and however often. */
    public static Optional<End> ofStep(WorkflowContext workflow, TaskContext step) {
        Optional<End> known = known(step, Kind.STEP);
        return known.isPresent() ? known : WorkflowUtils.getTaskTimeout(workflow.definition().application(),
                        workflow.definition().workflow(), step.task())
                .map(limit -> begin(workflow, step, Kind.STEP, limit.apply(workflow, step, step.rawInput())));
    }

    /** The end of all attempts of a {@code try} that has begun with its attempts. */
    public static Optional<End> ofRetry(TaskContext step) {
        return known(step, Kind.RETRY);
    }

    static End begin(WorkflowContext workflow, TaskContext step, Kind kind, Duration limit) {
        Duration whole = limit.compareTo(FOREVER) < 0 ? limit : FOREVER;
        boolean kept = whole.compareTo(AT_LEAST) > 0;
        Duration left = whole;
        Instant now = Instant.now();
        if (kept && workflow.instance() instanceof RestoredWorkflowInstance restored) {
            Optional<Instant> before = restored.timeLimit(step, kind);
            if (before.isPresent()) {
                left = Duration.between(now, before.get());
                Duration least = restored.onlyWaits(step) ? Duration.ZERO : AT_LEAST;
                left = left.compareTo(least) < 0 ? least : left.compareTo(whole) > 0 ? whole : left;
            }
        }
        End end = new End(whole, now.plus(left), System.nanoTime() + left.toNanos(), kept);
        synchronized (ENDS) {
            End first = ENDS.computeIfAbsent(step, __ -> new EnumMap<>(Kind.class)).putIfAbsent(kind, end);
            return first == null ? end : first;
        }
    }

    private static Optional<End> known(TaskContext step, Kind kind) {
        synchronized (ENDS) {
            Map<Kind, End> ends = ENDS.get(step);
            return ends == null ? Optional.empty() : Optional.ofNullable(ends.get(kind));
        }
    }

    /** Whether an end of this step is recorded. */
    static boolean areKept(TaskContext step) {
        synchronized (ENDS) {
            Map<Kind, End> ends = ENDS.get(step);
            return ends != null && ends.values().stream().anyMatch(End::kept);
        }
    }

    /**
     * Lets the engine's timer for a step end at the time above. The SDK has no setting for it: it calculates the time in the
     * constructor of the builder.
     */
    static TaskExecutorBuilder<?> applyTo(TaskExecutorBuilder<?> builder) {
        try {
            if (((Optional<?>) TIMEOUT.get(builder)).isPresent()) {
                WorkflowValueResolver<Duration> left =
                        (WorkflowContext workflow, TaskContext step, WorkflowModel input) -> ofStep(workflow, step).orElseThrow().left();
                TIMEOUT.set(builder, Optional.of(left));
            }
            return builder;
        } catch (IllegalAccessException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Field timeout() {
        try {
            Field field = AbstractTaskExecutorBuilder.class.getDeclaredField("timeout");
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException changed) {
            throw new IllegalStateException("this version of the workflow engine keeps the time limits of steps elsewhere", changed);
        }
    }
}
