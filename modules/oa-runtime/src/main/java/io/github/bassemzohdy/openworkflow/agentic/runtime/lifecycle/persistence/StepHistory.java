package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import io.serverlessworkflow.api.types.Export;
import io.serverlessworkflow.api.types.ForTask;
import io.serverlessworkflow.api.types.ForkTask;
import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowError;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.executors.TaskExecutor;
import io.serverlessworkflow.impl.executors.TransitionInfo;
import io.serverlessworkflow.impl.persistence.CompletedTaskInfo;
import io.serverlessworkflow.impl.persistence.PersistenceTaskInfo;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Where a restored workflow goes on.
 *
 * <p>After a restart the engine begins at the first step of the workflow, and asks for the record of each step before it
 * runs it. The pinned persistence module answers by position alone. That fails when the workflow passed a position more
 * than once: a step leads back to an earlier one ("ask again"), a {@code for} loop, a retried {@code try}, a called
 * function. So each step is recorded with the lists of steps around it ({@link #around}): which run of the enclosing step
 * it belongs to, and which attempt or pass of that run.
 *
 * <p>Each list that was running then goes on after the last step that completed in it:
 * <ul>
 *   <li>No completed step runs again, and nothing from an earlier round is taken for a later one.
 *   <li>The step that was running keeps its number, which is part of the identity of waits and calls.
 *   <li>A step that was left out because of its {@code if} stays left out.
 *   <li>A retried {@code try} goes on in the attempt in which it was.
 *   <li>A failure that the workflow handled is not tried again: its handling goes on, or the rest of the delay before the
 *       next attempt ({@link RecordedTryExecutor}).
 *   <li>A {@code for} loop counts its passes again. The passes that are over return what they returned before.
 *   <li>A {@code listen} with {@code foreach} listens again. The steps for its earlier events are not continued.
 * </ul>
 *
 * <p>On its way to these places the engine evaluates each {@code if}, and the input of the steps around the running ones,
 * again. They must see the context of that time, but the whole workflow has only one. So parallel branches come to their
 * places one after another, and no step runs before they are all there. Then they go on with the newest context.
 *
 * <p>Limits:
 * <ul>
 *   <li>A step that failed leaves no record of its own, so a retry can get the number of the failed run, unless that run
 *       waited for an event and its wait was registered.
 *   <li>An earlier version did not record that a workflow handled a failure. If the workflow stopped meanwhile, the step
 *       that failed runs again. If it fails again, the handling goes on where it was. If not, the workflow goes on as if it
 *       had not failed; only in a parallel branch it keeps the context that the handling changed.
 *   <li>If several parallel branches change the context, and the workflow stopped after a step had changed it and before that
 *       step was recorded, a change in another branch can have kept that change. The step then makes it again.
 *   <li>If the {@code if} of a running step now has another result, because it depends on the time or on a change in a
 *       parallel branch, the engine leaves the rest of that step out.
 * </ul>
 */
final class StepHistory extends AbstractMap<String, PersistenceTaskInfo> {

    /**
     * A list of steps that follow each other: one part of one run of the step around it.
     *
     * @param step the position of the step around the list; empty for the list of the workflow itself
     * @param run  the number of that run
     * @param part which list of the step: its {@code try} or {@code catch}, one branch of a {@code fork}, or empty
     * @param pass the attempt of a {@code try}, or the pass of a {@code for}, counted from 0
     */
    record Scope(String step, int run, String part, int pass) {
        private Run around() {
            return new Run(step, run);
        }

        private Scope with(String otherPart) {
            return new Scope(step, run, otherPart, pass);
        }

        /** The attempt whose failure this list handles. */
        Scope attempt() {
            return with(TRY);
        }

        /** One of the attempts of a {@code try}. What handles a failure counts for itself. */
        boolean isAttempt() {
            return part.equals(TRY);
        }

        private boolean isBranch() {
            return part.startsWith("/");
        }
    }

    /**
     * One recorded step.
     *
     * @param around    the lists around the step, from the outside in
     * @param exports   whether the step changes the context of the workflow
     * @param completed false for a retry that was started and has not completed
     * @param order     later records of the workflow have higher values
     * @param info      reads the complete record; called in the constructor, only for steps that are needed
     */
    record Step(String position, int number, List<Scope> around, boolean exports, boolean completed, long order,
                Supplier<PersistenceTaskInfo> info) {
        private Run run() {
            return new Run(position, number);
        }
    }

    /**
     * A failure that the workflow handles, recorded before the handling begins.
     *
     * @param position    of the {@code try}
     * @param number      which run of it
     * @param attempt     which attempt of that run failed
     * @param around      the lists around the {@code try}
     * @param nextAttempt when the next attempt begins; null if that was not decided yet
     * @param order       as for the steps
     */
    record Failure(String position, int number, int attempt, List<Scope> around, WorkflowError error, Instant nextAttempt,
                   long order) {
        private Run run() {
            return new Run(position, number);
        }

        private Scope handling() {
            return new Scope(position, number, CATCH, attempt);
        }
    }

    /**
     * When the time of a run is over.
     *
     * @param around the lists around the step. With others the record is of an earlier run.
     */
    record TimeLimit(String position, TimeLimits.Kind kind, List<Scope> around, Instant end) {
    }

    /**
     * The registered waits for an event, by the position of their step.
     *
     * @param over how many runs of the step are over, as its waits show it
     * @param open the steps whose last wait can still be answered
     */
    record Waits(Map<String, Integer> over, Set<String> open) {
    }

    /** @param output of the last step that completed in a {@code catch} before, if there is one: the next steps begin with it */
    record Resumption(int attempt, WorkflowError error, Instant nextAttempt, Optional<WorkflowModel> output) {
    }

    private record Run(String step, int number) {
    }

    /**
     * The workflow itself and its parallel branches have a turn each to come to their place.
     *
     * @param over    completes when they are there
     * @param context the context of the workflow when they began
     */
    private record Turn(CompletableFuture<Void> over, WorkflowModel context) {
    }

    /** The context of the workflow at some time. Without a value nothing had changed it yet. */
    private record Context(Optional<WorkflowModel> value) {
        private void restore(WorkflowContext workflow) {
            workflow.context(value.orElseGet(() -> workflow.definition().application().contextFactory().fromNull()));
        }
    }

    private static final Scope WORKFLOW = new Scope("", 0, "", 0);
    private static final String TRY = "try";
    private static final String CATCH = "catch";
    private static final String EVENT = "event";

    private final Map<Scope, CompletedTaskInfo> last = new HashMap<>();
    private final Map<Scope, Run> running = new HashMap<>(); // The step of each list that was running, if it has a record.
    private final Map<Run, Integer> passes = new HashMap<>(); // The latest one, for each run with steps inside.
    private final Map<String, Integer> numbers = new HashMap<>(); // The highest one, for each position.
    private final Supplier<Waits> waits;
    private Waits waited = new Waits(Map.of(), Set.of());
    private final Map<Scope, Context> attempts = new HashMap<>(); // The context before each attempt after the first.
    private final Map<Scope, Context> handled = new HashMap<>(); // The context before the steps in each catch. Needed if its failure has no record.
    private final Map<Run, Failure> failures = new HashMap<>(); // The latest one of each run.
    private final Map<Run, Context> failed = new HashMap<>(); // The context at that failure.
    private final List<TimeLimit> limits; // Of steps that were running.
    private final Context newest;
    private final Map<String, Object> metadata;

    private final LinkedHashMap<Scope, Turn> turns = new LinkedHashMap<>();
    private int openTurns;
    private CompletableFuture<Void> arrived; // Completes when all turns are over.

    /** @param waits reads the registered waits for an event */
    StepHistory(Collection<Step> steps, Collection<Failure> handledFailures, Collection<TimeLimit> limits,
                Supplier<Waits> waits) {
        this.limits = new ArrayList<>(limits);
        this.waits = waits;
        Set<Run> completed = steps.stream().filter(Step::completed).map(Step::run).collect(Collectors.toSet());
        Map<Scope, Long> beginnings = new HashMap<>(); // The earliest record of each attempt after the first.
        Map<Scope, Long> progress = new HashMap<>(); // The latest record in each list, and inside its steps.
        for (Step step : steps) {
            numbers.merge(step.position(), step.number(), Math::max);
            for (Scope list : step.around()) {
                numbers.merge(list.step(), list.run(), Math::max);
                if (list.pass() > 0 && (list.part().equals(TRY) || list.part().equals(CATCH))) {
                    beginnings.merge(list.with(TRY), step.order(), Math::min);
                }
                progress.merge(list, step.order(), Math::max);
            }
        }
        for (Failure failure : handledFailures) {
            failures.merge(failure.run(), failure, (one, other) -> one.attempt() > other.attempt() ? one : other);
            for (Scope list : lists(failure)) {
                numbers.merge(list.step(), list.run(), Math::max);
            }
        }

        Map<Scope, Step> lastSteps = new HashMap<>();
        for (Step step : steps) {
            boolean goesOn = follow(step.around(), step.order(), completed, progress);
            Scope list = step.around().isEmpty() ? WORKFLOW : step.around().getLast();
            if (goesOn && step.completed()) {
                lastSteps.merge(list, step, StepHistory::later);
            } else if (goesOn && step.number() == numbers.get(step.position())) { // Else the step ran again after it.
                running.merge(list, step.run(), StepHistory::higher);
            }
        }

        for (Failure failure : handledFailures) {
            follow(lists(failure), failure.order(), completed, progress);
        }

        // Only now are complete records read: those with which the workflow goes on.
        lastSteps.forEach((list, step) -> last.put(list, (CompletedTaskInfo) step.info().get()));
        beginnings.forEach((list, order) -> attempts.put(list, context(steps, step -> step.order() < order)));
        failures.forEach((run, failure) -> failed.put(run, context(steps, step -> step.order() < failure.order())));
        for (Step step : lastSteps.values()) {
            List<Scope> lists = step.around().stream().takeWhile(list -> !list.isBranch()).toList();
            for (int i = 0; i < lists.size(); i++) {
                if (lists.get(i).part().equals(CATCH)) {
                    // Without this handling, and that of the steps around it if the handling failed too.
                    Set<Scope> handling = lists.subList(0, i + 1).stream().map(list -> list.with(CATCH))
                            .collect(Collectors.toSet());
                    handled.put(lists.get(i), context(steps, other -> Collections.disjoint(other.around(), handling)));
                }
            }
        }
        newest = context(steps, step -> true);
        metadata = steps.stream().reduce(StepHistory::later).map(step -> step.info().get().additionalObjects()).orElse(null);
        begin();
    }

    /**
     * Notes the lists in which the workflow was at this record.
     *
     * @return whether the innermost list goes on after it
     */
    private boolean follow(List<Scope> lists, long order, Set<Run> completed, Map<Scope, Long> progress) {
        Scope list = WORKFLOW;
        boolean goesOn = true;
        for (Scope inside : lists) {
            goesOn = goesOn && !completed.contains(inside.around());
            if (goesOn) {
                running.merge(list, inside.around(), StepHistory::higher);
                passes.merge(inside.around(), inside.pass(), Math::max);
            }
            // If the attempt got further after this step of its catch, the step belongs to an earlier failure.
            boolean outdated = inside.part().equals(CATCH) && progress.getOrDefault(inside.with(TRY), 0L) > order;
            goesOn = goesOn && !outdated && !inside.part().equals(EVENT);
            list = inside;
        }
        return goesOn;
    }

    /** The failure belongs to the handling that begins with it. */
    private static List<Scope> lists(Failure failure) {
        return Stream.concat(failure.around().stream(), Stream.of(failure.handling())).toList();
    }

    /** The attempts around a step. When one of them has failed, the step does not count any more. */
    static List<Scope> attempts(TaskContext step) {
        return around(step).stream().filter(list -> list.part().equals(TRY)).toList();
    }

    /** The lists around a step, from the outside in. The step is recorded with them. */
    static List<Scope> around(TaskContext step) {
        List<Scope> lists = new ArrayList<>();
        for (TaskContext inner = step; inner.parent().isPresent(); inner = inner.parent().get()) {
            lists.addFirst(scope(inner));
        }
        return List.copyOf(lists);
    }

    /** Whether the step goes on with a wait from before the restart, which can still have its answer. */
    synchronized boolean goesOnWithItsWait(TaskContext step) {
        return waited.open().contains(step.position().jsonPointer());
    }

    /** Each record is used once, because later the same step can run again in the same list. */
    synchronized Optional<Instant> timeLimit(TaskContext step, TimeLimits.Kind kind) {
        String position = step.position().jsonPointer();
        List<Scope> around = around(step);
        for (TimeLimit limit : limits) {
            if (limit.position().equals(position) && limit.kind() == kind && limit.around().equals(around)) {
                limits.remove(limit);
                return Optional.of(limit.end());
            }
        }
        return Optional.empty();
    }

    /** Whether the step changes the context of the workflow. The step is recorded with this. */
    static boolean exports(TaskContextData step) {
        Export export = step.task().getExport();
        return export != null && export.getAs() != null;
    }

    /**
     * Called before the first attempt of a {@code try}.
     *
     * @return the failure with which it goes on, if the latest attempt had failed
     */
    synchronized Optional<Resumption> handledFailure(WorkflowContext workflow, TaskContext attempted) {
        Run run = new Run(attempted.position().jsonPointer(), attempted.iteration());
        Failure failure = failures.remove(run);
        if (failure == null || passes.getOrDefault(run, 0) > failure.attempt()) { // The next attempt was running.
            return Optional.empty();
        }
        if (!arrived.isDone()) {
            failed.get(run).restore(workflow);
        }
        // The output of the failed attempt's catch counts only if that is over. Else restore() completes its steps.
        CompletedTaskInfo output = outputOfCatch(run, failure.attempt() - (failure.nextAttempt() == null ? 1 : 0));
        return Optional.of(new Resumption(failure.attempt(), failure.error(), failure.nextAttempt(),
                Optional.ofNullable(output).map(CompletedTaskInfo::model)));
    }

    /** The last step that completed in the catch of this attempt. If none did, the attempt before counts. */
    private CompletedTaskInfo outputOfCatch(Run attempted, int pass) {
        CompletedTaskInfo output = null;
        for (int earlier = pass; earlier >= 0; earlier--) { // Each one is used once, also those that no longer count.
            CompletedTaskInfo found = last.remove(new Scope(attempted.step(), attempted.number(), CATCH, earlier));
            output = output == null ? found : output;
        }
        return output;
    }

    private static Scope scope(TaskContext step) {
        TaskContext around = step.parent().orElse(null);
        if (around == null) {
            return WORKFLOW;
        }
        String position = around.position().jsonPointer();
        int run = around.iteration();
        String inside = step.position().jsonPointer();
        if (around.task() instanceof TryTask) { // Its position is that of the list to try: ".../try".
            return new Scope(position, run, inside.startsWith(position + "/") ? TRY : CATCH, step.retryAttempt());
        } else if (around.task() instanceof ForTask loop) {
            return new Scope(position, run, "", (Integer) around.variables().get(loop.getFor().getAt()));
        } else if (around.task() instanceof ForkTask) { // Its branches run side by side, so each one is a list.
            return new Scope(position, run, inside.substring(position.length()), 0);
        }
        return new Scope(position, run, around.task() instanceof ListenTask ? EVENT : "", 0);
    }

    /** The metadata of the workflow in its latest record, if there is one. */
    Optional<Map<String, Object>> metadata() {
        return Optional.ofNullable(metadata);
    }

    /**
     * Called shortly before the workflow goes on, because until then more waits can end. The number of a run identifies its
     * wait. So a step goes on with a wait that can still be answered, and begins a new one if the wait is over.
     */
    void prepare() {
        Waits read = waits.get();
        synchronized (this) {
            waited = read;
        }
    }

    /**
     * Called before each step. Completes the step from the record, or prepares it so that the engine runs it.
     *
     * @param counted how often each position has run; the engine adds one for a step that it runs
     */
    synchronized void restore(WorkflowContext workflow, TaskContext step, Map<String, Integer> counted) {
        Scope list = scope(step);
        if (list.isBranch() && !arrived.isDone()) {
            Turn turn = turns.get(list);
            if (turn == null) {
                complete(workflow, step, null, new TransitionInfo(inTurn(workflow, step), false));
                return;
            }
            workflow.context(turn.context());
        }
        int pass = passes.getOrDefault(list.around(), 0);
        if (list.part().equals(TRY) && list.pass() < pass) { // The engine begins with the first attempt.
            step.parent().get().tryRetryCount(pass);
            step.retryAttempt(pass);
            list = scope(step);
            if (!arrived.isDone()) {
                attempts.get(list).restore(workflow);
            }
        }
        if (list.part().equals(CATCH) && handled.remove(list) != null) {
            begin(); // The step has failed again. Now the engine comes to the place where the failure was handled.
        }
        Run next = running.get(list);
        CompletedTaskInfo done = last.remove(list);
        if (list.part().equals(TRY)) { // It begins with the output of the catch before it, and so does the next catch.
            CompletedTaskInfo before = outputOfCatch(list.around(), list.pass() - 1);
            if (before != null) {
                step.parent().get().rawOutput(before.model());
                done = done == null && next != null ? before : done;
            }
        }
        String position = step.position().jsonPointer();
        if (list.part().isEmpty() && list.pass() < pass) { // This pass of a loop is over.
            complete(workflow, step, done, transition(workflow, null, false));
        } else if (next != null && (done != null || !next.step().equals(position))) {
            // The steps up to the one that was running have completed, or were left out.
            complete(workflow, step, done, transition(workflow, next.step(), false));
        } else if (done != null) {
            complete(workflow, step, done, transition(workflow, done.nextPosition(), done.isEndNode()));
        } else if (next != null) {
            running.remove(list);
            counted.put(position, next.number() - 1);
        } else {
            counted.merge(position, numbers.getOrDefault(position, 0), Math::max);
        }
        if (step.task() instanceof ListenTask) { // Not the call of a function that listens: it has the same position.
            counted.merge(position, waited.over().getOrDefault(position, 0), Math::max);
        }
    }

    /** @param done the last step that completed up to this place; if nothing ran, the output is the input */
    private void complete(WorkflowContext workflow, TaskContext step, CompletedTaskInfo done, TransitionInfo transition) {
        step.transition(transition);
        step.completedAt(done == null ? step.startedAt() : done.instant());
        if (done != null) {
            step.output(done.model());
        }
        if (done != null && !arrived.isDone()) {
            workflow.context(done.context());
        }
    }

    private static TransitionInfo transition(WorkflowContext workflow, String next, boolean end) {
        return new TransitionInfo(next == null ? null : workflow.definition().taskExecutor(next), end);
    }

    private void begin() {
        turns.clear();
        turns.put(WORKFLOW, new Turn(new CompletableFuture<>(), null));
        openTurns = 1;
        arrived = new CompletableFuture<>();
    }

    /** Runs the first step of a branch when the turn before is over. All branches begin with the context of the fork. */
    private TaskExecutor<?> inTurn(WorkflowContext workflow, TaskContext step) {
        Scope branch = scope(step);
        WorkflowModel context = turns.entrySet().stream().filter(turn -> turn.getKey().around().equals(branch.around()))
                .map(turn -> turn.getValue().context()).findFirst().orElse(null);
        if (context == null) { // It is the first branch. The turns of all branches come after the one of the steps around them.
            TaskContext fork = step.parent().orElseThrow();
            context = workflow.context();
            openTurns += ((ForkTask) fork.task()).getFork().getBranches().size();
            arrive(workflow, fork);
        }
        CompletableFuture<Void> before = turns.lastEntry().getValue().over();
        turns.put(branch, new Turn(new CompletableFuture<>(), context));
        return (same, around, input) -> before
                .thenComposeAsync(__ -> same.definition().taskExecutor(step.position().jsonPointer())
                        .apply(same, around, input), same.definition().application().executorService())
                .whenComplete((end, failure) -> arrive(workflow, step));
    }

    /** The branch around this step has come to the place where it was, or to its end. */
    private synchronized void arrive(WorkflowContext workflow, TaskContext step) {
        Turn turn = turns.get(around(step).reversed().stream().filter(Scope::isBranch).findFirst().orElse(WORKFLOW));
        if (!arrived.isDone() && turn != null && turn.over().complete(null) && --openTurns == 0) {
            // A step that failed must not see what the handling of its failure has changed.
            around(step).reversed().stream().filter(list -> list.part().equals(TRY))
                    .map(list -> handled.get(list.with(CATCH))).filter(Objects::nonNull).findFirst().orElse(newest)
                    .restore(workflow);
            arrived.complete(null);
        }
    }

    /** Whether steps inside this one were running, so that the engine only comes to them again. */
    boolean isOnTheWay(TaskContext step) {
        return passes.containsKey(new Run(step.position().jsonPointer(), step.iteration()))
                && !(step.task() instanceof ListenTask);
    }

    /**
     * Called before the engine runs a step, and before it ends one.
     *
     * @return completes when all parallel branches have come to the place where they were
     */
    synchronized CompletableFuture<Void> goOn(WorkflowContext workflow, TaskContext step) {
        arrive(workflow, step);
        return arrived;
    }

    /** Called for each step that the engine completes after the restore. */
    synchronized void completed(TaskContext step) {
        // The attempts around this step got further. What is recorded in their catch is about an earlier failure.
        around(step).stream().filter(list -> list.part().equals(TRY)).map(list -> list.with(CATCH)).forEach(list -> {
            last.remove(list);
            running.remove(list);
            handled.remove(list);
        });
    }

    /** How often each position ran, as {@link CompletedTaskInfo#iteration}. The other values are not set. */
    @Override
    public Set<Entry<String, PersistenceTaskInfo>> entrySet() {
        Set<Entry<String, PersistenceTaskInfo>> entries = new LinkedHashSet<>();
        numbers.forEach((position, number) -> entries.add(Map.entry(position,
                new CompletedTaskInfo(null, null, null, false, null, number))));
        return entries;
    }

    /** The SDK's own restored instance asks by position alone. It must fail instead of running steps again. */
    @Override
    public PersistenceTaskInfo remove(Object position) {
        throw new UnsupportedOperationException("a position alone does not identify a recorded step");
    }

    /**
     * The context after the newest of these steps. Only the record of a step that changes the context is used: that of
     * another one can hold a change whose step, in a parallel branch, was not recorded and runs again.
     */
    private static Context context(Collection<Step> steps, Predicate<Step> which) {
        return new Context(steps.stream().filter(step -> step.completed() && step.exports()).filter(which)
                .reduce(StepHistory::later).map(step -> ((CompletedTaskInfo) step.info().get()).context()));
    }

    private static Run higher(Run one, Run other) {
        return one.number() > other.number() ? one : other;
    }

    private static Step later(Step one, Step other) {
        return one.order() > other.order() ? one : other;
    }
}
