/*
 * Copyright 2020-Present The Serverless Workflow Specification Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.api.types.CatchErrors;
import io.serverlessworkflow.api.types.ErrorFilter;
import io.serverlessworkflow.api.types.FlowDirective;
import io.serverlessworkflow.api.types.Retry;
import io.serverlessworkflow.api.types.RetryBackoff;
import io.serverlessworkflow.api.types.RetryLimit;
import io.serverlessworkflow.api.types.RetryPolicy;
import io.serverlessworkflow.api.types.TaskItem;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.api.types.TryTaskCatch;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowError;
import io.serverlessworkflow.impl.WorkflowException;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowMutablePosition;
import io.serverlessworkflow.impl.WorkflowPredicate;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.WorkflowValueResolver;
import io.serverlessworkflow.impl.executors.RegularTaskExecutor;
import io.serverlessworkflow.impl.executors.TaskExecutor;
import io.serverlessworkflow.impl.executors.TaskExecutorBuilder;
import io.serverlessworkflow.impl.executors.TaskExecutorHelper;
import io.serverlessworkflow.impl.executors.TransitionInfo;
import io.serverlessworkflow.impl.executors.TransitionInfoBuilder;
import io.serverlessworkflow.impl.executors.retry.ConstantRetryIntervalFunction;
import io.serverlessworkflow.impl.executors.retry.ExponentialRetryIntervalFunction;
import io.serverlessworkflow.impl.executors.retry.LinearRetryIntervalFunction;
import io.serverlessworkflow.impl.executors.retry.RetryIntervalFunction;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs a {@code try}. Adapted from the pinned SDK's TryExecutor (Apache-2.0), which keeps a failure in memory only.
 *
 * <p>The differences:
 * <ul>
 *   <li>A failure is recorded before the workflow handles it, and the time of the next attempt before the delay. After a
 *       restart the workflow goes on with the handling, or waits for the rest of the delay.
 *   <li>Without {@code catch.as} the error is called {@code error}, as the DSL defines it.
 *   <li>The next attempt begins in a thread of the application.
 * </ul>
 */
final class RecordedTryExecutor extends RegularTaskExecutor<TryTask> {
    private static final String DEFAULT_ERROR_VARIABLE = "error";

    private final Builder settings;
    private TransitionInfo catchTransition;

    static final class Builder extends RegularTaskExecutorBuilder<TryTask, RecordedTryExecutor> {
        private final EngineRecords records;
        private final Optional<WorkflowPredicate> when;
        private final Optional<WorkflowPredicate> exceptWhen;
        private final CatchErrors errors;
        private final String errorVariable;
        private final TaskExecutor<?> tried;
        private final TaskExecutor<?> handling; // May be null.
        private final FlowDirective then;
        private final RetryRule retry; // May be null.
        private TransitionInfoBuilder catchTransition;

        Builder(WorkflowMutablePosition position, TryTask task, WorkflowDefinition definition, EngineRecords records) {
            super(position, task, definition);
            this.records = Objects.requireNonNull(records, "records");
            TryTaskCatch caught = Objects.requireNonNull(task.getCatch(), "Catch property is mandatory for Try task");
            when = WorkflowUtils.optionalPredicate(application, caught.getWhen());
            exceptWhen = WorkflowUtils.optionalPredicate(application, caught.getExceptWhen());
            errors = caught.getErrors();
            errorVariable = caught.getAs() == null ? DEFAULT_ERROR_VARIABLE : caught.getAs();
            then = caught.getThen();
            retry = policy(caught.getRetry()).map(policy -> new RetryRule(application, policy)).orElse(null);
            List<TaskItem> steps = caught.getDo();
            // In this order, because the second call extends the position of this step.
            handling = steps == null || steps.isEmpty() ? null
                    : TaskExecutorHelper.createExecutorList(position.copy().addProperty("catch"), steps, definition);
            tried = TaskExecutorHelper.createExecutorList(position, task.getTry(), definition, "try");
        }

        private Optional<RetryPolicy> policy(Retry retry) {
            if (retry == null) {
                return Optional.empty();
            }
            String name = retry.getRetryPolicyReference();
            if (retry.getRetryPolicyDefinition() != null || name == null) {
                return Optional.ofNullable(retry.getRetryPolicyDefinition());
            }
            RetryPolicy named = workflow.getUse().getRetries().getAdditionalProperties().get(name);
            if (named == null) {
                throw new IllegalStateException("Retry policy " + name + " was not found");
            }
            return Optional.of(named);
        }

        @Override
        public void connect(Map<String, TaskExecutorBuilder<?>> connections) {
            super.connect(connections);
            catchTransition = then == null ? null : next(then, connections);
        }

        @Override
        protected RecordedTryExecutor buildInstance() {
            return new RecordedTryExecutor(this);
        }

        @Override
        protected void buildTransition(RecordedTryExecutor instance) {
            super.buildTransition(instance);
            if (catchTransition != null) {
                var next = catchTransition.next();
                instance.catchTransition = new TransitionInfo(next == null ? null : next.build(), catchTransition.isEndNode());
            }
        }
    }

    /** When there is another attempt, and after which delay. */
    private static final class RetryRule {
        private final int attempts;
        private final RetryIntervalFunction delay;
        private final Optional<WorkflowPredicate> when;
        private final Optional<WorkflowPredicate> exceptWhen;
        private final Optional<WorkflowValueResolver<Duration>> attemptLimit;
        private final Optional<WorkflowValueResolver<Duration>> limit;

        RetryRule(WorkflowApplication application, RetryPolicy policy) {
            RetryLimit limits = policy.getLimit();
            var ofAttempt = limits == null ? null : limits.getAttempt();
            attempts = ofAttempt == null ? Integer.MAX_VALUE - 1 : ofAttempt.getCount();
            attemptLimit = ofAttempt == null || ofAttempt.getDuration() == null ? Optional.empty()
                    : Optional.of(WorkflowUtils.fromTimeoutAfter(application, ofAttempt.getDuration()));
            limit = limits == null || limits.getDuration() == null ? Optional.empty()
                    : Optional.of(WorkflowUtils.fromTimeoutAfter(application, limits.getDuration()));
            when = WorkflowUtils.optionalPredicate(application, policy.getWhen());
            exceptWhen = WorkflowUtils.optionalPredicate(application, policy.getExceptWhen());
            RetryBackoff backoff = policy.getBackoff();
            if (backoff != null && backoff.getLinearBackoff() != null) {
                delay = new LinearRetryIntervalFunction(application, policy.getDelay(), policy.getJitter());
            } else if (backoff != null && backoff.getExponentialBackOff() != null) {
                delay = new ExponentialRetryIntervalFunction(application, policy.getDelay(), policy.getJitter());
            } else {
                delay = new ConstantRetryIntervalFunction(application, policy.getDelay(), policy.getJitter());
            }
        }
    }

    private RecordedTryExecutor(Builder builder) {
        super(builder);
        settings = builder;
    }

    @Override
    protected CompletableFuture<TaskContext> execute(WorkflowContext workflow, TaskContext step) {
        step.transition(transition); // Before the attempt, because the handling of a failure can set another one.
        return internalExecute(workflow, step).thenApply(step::rawOutput);
    }

    @Override
    protected CompletableFuture<WorkflowModel> internalExecute(WorkflowContext workflow, TaskContext step) {
        Optional<TimeLimits.End> limit = rule().flatMap(retry -> retry.limit)
                .map(value -> value.apply(workflow, step, step.input())).filter(value -> value.toMillis() > 0)
                .map(value -> TimeLimits.begin(workflow, step, TimeLimits.Kind.RETRY, value));
        CompletableFuture<Void> recorded = limit.filter(TimeLimits.End::kept)
                .map(end -> settings.records.timeLimitBegins(workflow, step, TimeLimits.Kind.RETRY, end.time()))
                .orElseGet(() -> CompletableFuture.completedFuture(null));
        return recorded.thenCompose(__ -> limited(attempts(workflow, step), limit.map(TimeLimits.End::left)))
                .exceptionallyCompose(failure -> CompletableFuture.failedFuture(
                        cause(failure) instanceof TimeoutException timeout ? timedOut(timeout, step) : failure));
    }

    private CompletableFuture<WorkflowModel> attempts(WorkflowContext workflow, TaskContext step) {
        return failureBeforeTheRestart(workflow, step).map(failure -> goOn(workflow, step, failure))
                .orElseGet(() -> attempt(workflow, step, step.input()));
    }

    private Optional<RetryRule> rule() {
        return Optional.ofNullable(settings.retry);
    }

    private static Optional<StepHistory.Resumption> failureBeforeTheRestart(WorkflowContext workflow, TaskContext step) {
        return workflow.instance() instanceof RestoredWorkflowInstance restored
                ? restored.handledFailure(workflow, step) : Optional.empty();
    }

    /** The decision to handle this failure was made before the restart, so the filters are not asked again. */
    private CompletableFuture<WorkflowModel> goOn(WorkflowContext workflow, TaskContext step, StepHistory.Resumption failure) {
        failure.output().ifPresent(step::rawOutput);
        if (settings.retry != null) {
            step.tryRetryCount(failure.attempt() + (failure.nextAttempt() == null ? 0 : 1));
        }
        if (failure.nextAttempt() == null) {
            return handle(workflow, step, new WorkflowException(failure.error()));
        }
        return comeToThePlace(workflow, step).thenCompose(__ -> attemptAt(failure.nextAttempt(), workflow, step));
    }

    private CompletableFuture<WorkflowModel> attempt(WorkflowContext workflow, TaskContext step, WorkflowModel input) {
        if (settings.retry != null && step.tryRetryCount().isEmpty()) {
            step.tryRetryCount(0);
        }
        return limited(TaskExecutorHelper.processTaskList(settings.tried, workflow, Optional.of(step), input),
                rule().flatMap(retry -> retry.attemptLimit).map(limit -> limit.apply(workflow, step, input))
                        .filter(limit -> limit.toMillis() > 0))
                .exceptionallyCompose(failure -> failed(workflow, step, failure));
    }

    private CompletableFuture<WorkflowModel> failed(WorkflowContext workflow, TaskContext step, Throwable failure) {
        WorkflowException exception;
        if (cause(failure) instanceof TimeoutException timeout) {
            exception = timedOut(timeout, step);
        } else if (cause(failure) instanceof WorkflowException known) {
            exception = known;
        } else {
            return CompletableFuture.failedFuture(failure);
        }
        WorkflowError error = exception.getWorkflowError();
        if (!matches(settings.errors, error) || !WorkflowUtils.whenExceptTest(settings.when, settings.exceptWhen, workflow,
                step, workflow.definition().application().modelFactory().fromAny(error))) {
            return CompletableFuture.failedFuture(exception);
        }
        if (settings.handling == null && settings.retry == null) {
            return end(step);
        }
        // A time limit comes from the only timer thread of the JVM, which must not wait for the database.
        return CompletableFuture.supplyAsync(() -> settings.records.failureHandled(workflow, step, attempt(step), error, null),
                        executor(workflow))
                .thenCompose(stored -> stored)
                .thenCompose(__ -> handle(workflow, step, exception));
    }

    private CompletableFuture<WorkflowModel> handle(WorkflowContext workflow, TaskContext step, WorkflowException failure) {
        step.variables().put(settings.errorVariable, failure.getWorkflowError());
        CompletableFuture<WorkflowModel> handled = settings.handling == null
                ? CompletableFuture.completedFuture(step.rawOutput())
                : TaskExecutorHelper.processTaskList(settings.handling, workflow, Optional.of(step), step.rawOutput());
        return settings.retry == null ? handled.thenCompose(__ -> end(step))
                : handled.thenCompose(output -> comeToThePlace(workflow, step))
                        .thenCompose(__ -> retry(workflow, step, failure));
    }

    private CompletableFuture<WorkflowModel> retry(WorkflowContext workflow, TaskContext step, WorkflowException failure) {
        RetryRule rule = settings.retry;
        WorkflowModel input = step.rawOutput();
        int failed = step.tryRetryCount().orElseThrow();
        if (failed >= rule.attempts || !WorkflowUtils.whenExceptTest(rule.when, rule.exceptWhen, workflow, step, input)) {
            return catchTransition == null ? CompletableFuture.failedFuture(failure) : end(step);
        }
        step.tryRetryCount(failed + 1);
        Instant next = Instant.now().plus(rule.delay.apply(workflow, step, input, failed + 1));
        return settings.records.failureHandled(workflow, step, failed, failure.getWorkflowError(), next)
                .thenCompose(__ -> attemptAt(next, workflow, step));
    }

    private CompletableFuture<WorkflowModel> attemptAt(Instant time, WorkflowContext workflow, TaskContext step) {
        long delay = millisUntil(time, Instant.now());
        return CompletableFuture.supplyAsync(() -> attempt(workflow, step, step.rawOutput()),
                CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS, executor(workflow))).thenCompose(end -> end);
    }

    /** Rounded up, because an attempt must not begin before its time. */
    static long millisUntil(Instant time, Instant now) {
        return Math.max(0, Duration.between(now, time).plusNanos(999_999).toMillis());
    }

    private CompletableFuture<WorkflowModel> end(TaskContext step) {
        if (catchTransition != null) {
            step.transition(catchTransition);
        }
        return CompletableFuture.completedFuture(step.rawOutput());
    }

    /** After a restart nothing new begins before all parallel branches have come to the place where they were. */
    private static CompletableFuture<Void> comeToThePlace(WorkflowContext workflow, TaskContext step) {
        return workflow.instance() instanceof RestoredWorkflowInstance restored
                ? restored.goOn(workflow, step) : CompletableFuture.completedFuture(null);
    }

    /** The steps inside have this number too, see the constructor of {@link TaskContext}. */
    static int attempt(TaskContext step) {
        return step.tryRetryCount().orElse(step.retryAttempt());
    }

    private static Executor executor(WorkflowContext workflow) {
        return workflow.definition().application().executorService();
    }

    private static Throwable cause(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    private static WorkflowException timedOut(TimeoutException timeout, TaskContext step) {
        return new WorkflowException(WorkflowError.timeout().instance(step.position().jsonPointer())
                .title(timeout.getMessage()).build(), timeout);
    }

    private static CompletableFuture<WorkflowModel> limited(CompletableFuture<WorkflowModel> steps, Optional<Duration> limit) {
        return limit.isEmpty() ? steps : steps.copy().orTimeout(limit.get().toMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((end, failure) -> {
                    if (cause(failure) instanceof TimeoutException && !steps.isDone()) {
                        steps.cancel(true);
                    }
                });
    }

    private static boolean matches(CatchErrors errors, WorkflowError error) {
        if (errors == null) {
            return true;
        }
        ErrorFilter filter = errors.getWith();
        return matches(filter.getType(), error.type()) && (filter.getStatus() <= 0 || filter.getStatus() == error.status())
                && matches(filter.getInstance(), error.instance()) && matches(filter.getTitle(), error.title())
                && matches(filter.getDetail(), error.detail());
    }

    private static boolean matches(String expected, String actual) {
        return expected == null || expected.equals(actual);
    }
}
