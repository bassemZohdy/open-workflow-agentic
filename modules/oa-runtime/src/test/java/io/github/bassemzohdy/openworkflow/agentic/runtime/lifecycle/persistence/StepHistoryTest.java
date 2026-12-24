package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import static io.serverlessworkflow.impl.WorkflowStatus.RUNNING;
import static io.serverlessworkflow.impl.WorkflowStatus.SUSPENDED;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.cloudevents.CloudEvent;
import io.cloudevents.core.builder.CloudEventBuilder;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepHistory.Scope;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepHistory.Step;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.api.types.Workflow;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowContextData;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.events.InMemoryEvents;
import io.serverlessworkflow.impl.events.TypeEventRegistration;
import io.serverlessworkflow.impl.events.TypeEventRegistrationBuilder;
import io.serverlessworkflow.impl.executors.AbstractTaskExecutor;
import io.serverlessworkflow.impl.persistence.CompletedTaskInfo;
import io.serverlessworkflow.impl.persistence.PersistenceInstanceWriter;
import io.serverlessworkflow.impl.persistence.PersistenceTaskInfo;
import io.serverlessworkflow.impl.persistence.PersistenceWorkflowInfo;
import io.serverlessworkflow.impl.persistence.RetriedTaskInfo;
import io.serverlessworkflow.impl.persistence.WorkflowPersistenceListener;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The real engine runs each definition, "crashes" after every checkpoint and continues from the records in memory. */
class StepHistoryTest {

    enum Definition {
        STRAIGHT("""
              - a: { set: { path: "${ .path + \\"a\\" }" } }
              - b: { set: { path: "${ .path + \\"b\\" }" } }
              - c: { set: { path: "${ .path + \\"c\\" }" } }
            """, "abc"),
        ASK_AGAIN("""
              - prepare: { set: { path: "${ .path + \\"p\\" }" } }
              - ask: { set: { path: "${ .path + \\"a\\" }" } }
              - decide:
                  switch:
                    - again: { when: "${ (.path | length) < 6 }", then: prepare }
                    - done: { then: finish }
              - finish: { set: { path: "${ .path + \\"f\\" }" } }
            """, "papapaf"),
        /** The condition holds only in a later round. A replay by number would give round one the answer of round three. */
        CONDITION_IN_A_LATER_ROUND("""
              - prepare: { set: { path: "${ .path + \\"p\\" }" } }
              - pay:
                  if: "${ (.path | length) == 5 }"
                  set: { path: "${ .path + \\"$\\" }" }
              - ask: { set: { path: "${ .path + \\"a\\" }" } }
              - decide:
                  switch:
                    - again: { when: "${ (.path | length) < 8 }", then: prepare }
                    - done: { then: end }
            """, "papap$apa"),
        ROUNDS_WITH_STEPS_INSIDE("""
              - round:
                  do:
                    - x: { set: { path: "${ .path + \\"x\\" }" } }
                    - inner:
                        do:
                          - y: { set: { path: "${ .path + \\"y\\" }" } }
                          - z: { set: { path: "${ .path + \\"z\\" }" } }
              - decide:
                  switch:
                    - again: { when: "${ (.path | length) < 7 }", then: round }
                    - done: { then: end }
            """, "xyzxyzxyz"),
        FOR_EACH("""
              - each:
                  for: { each: item, in: "${ [1, 2, 3, 4] }", at: index }
                  do:
                    - big:
                        if: "${ $item > 2 }"
                        set: { path: "${ .path + \\"B\\" + ($item | tostring) }" }
                    - rest:
                        if: "${ $item != 4 }"
                        set: { path: "${ .path + \\"r\\" + ($index | tostring) }" }
              - finish: { set: { path: "${ .path + \\"f\\" }" } }
            """, "r0r1B3r2B4f"),
        /** The second pass has nothing to do. The condition of the loop depends on what the passes changed. */
        FOR_EACH_WHILE("""
              - start:
                  set: { path: "" }
                  export: { as: "${ { left: 3 } }" }
              - each:
                  for: { each: item, in: "${ [1, 2, 3, 4, 5] }", at: index }
                  while: "${ $context.left > 0 and ($index == 0 or $context.begun) }"
                  do:
                    - work:
                        if: "${ $item != 2 }"
                        do:
                          - one: { set: { path: "${ .path + ($item | tostring) }" } }
                          - two:
                              set: { path: "${ .path + \\"+\\" }" }
                              export: { as: "${ { left: ($context.left - 1), begun: true } }" }
              - finish: { set: { path: "${ .path + \\"f\\" }" } }
            """, "1+3+4+f"),
        /** The condition of the round is no longer true when its first step has completed. */
        CONDITION_AROUND_A_ROUND("""
              - round:
                  if: "${ $context.asked != true }"
                  do:
                    - ask:
                        set: { path: "${ .path + \\"a\\" }" }
                        export: { as: "${ { asked: true } }" }
                    - left:
                        if: "${ $context.asked != true }"
                        set: { path: "${ .path + \\"!\\" }" }
                    - use: { set: { path: "${ .path + \\"u\\" }" } }
              - finish: { set: { path: "${ .path + \\"f\\" }" } }
            """, "auf"),
        /** The enclosing step changes the context when its steps have completed. */
        CHANGE_AT_THE_END_OF_A_ROUND("""
              - round:
                  do:
                    - x:
                        set: { path: "${ .path + \\"x\\" }" }
                        export: { as: "${ $context + { x: ((($context.x) // 0) + 1) } }" }
                    - y: { set: { path: "${ .path + \\"y\\" }" } }
                  export: { as: "${ $context + { rounds: ((($context.rounds) // 0) + 1) } }" }
              - decide:
                  switch:
                    - again: { when: "${ $context.rounds < 3 }", then: round }
                    - done: { then: finish }
              - finish: { set: { path: "${ .path + ($context.x | tostring) + ($context.rounds | tostring) }" } }
            """, "xyxyxy33"),
        FUNCTION_CALLED_TWICE("""
            use:
              functions:
                sign:
                  do:
                    - x: { set: { path: "${ .path + \\"x\\" }" } }
                    - y: { set: { path: "${ .path + \\"y\\" }" } }
                mark: { set: { path: "${ .path + \\"m\\" }" } }
            do:
              - both: { call: sign, with: { path: "${ .path }" } }
              - one: { call: mark, with: { path: "${ .path }" } }
              - decide:
                  switch:
                    - again: { when: "${ (.path | length) < 6 }", then: both }
                    - done: { then: end }
            """, "xymxym"),
        FOR_EACH_INSIDE_A_LOOP("""
              - outer:
                  for: { each: row, in: "${ [1, 2] }", at: rowIndex }
                  do:
                    - inner:
                        for: { each: cell, in: "${ [1, 2] }", at: cellIndex }
                        do:
                          - x: { set: { path: "${ .path + ($row | tostring) + ($cell | tostring) }" } }
                    - line: { set: { path: "${ .path + \\"|\\" }" } }
              - decide:
                  switch:
                    - again: { when: "${ (.path | length) < 12 }", then: outer }
                    - done: { then: end }
            """, "1112|2122|1112|2122|"),
        SIDE_BY_SIDE_IN_ROUNDS("""
              - both:
                  fork:
                    branches:
                      - left:
                          do:
                            - l1: { set: { path: "${ .path + \\"l\\" }" } }
                            - l2: { set: { path: "${ .path + \\"L\\" }" } }
                      - right:
                          do:
                            - r1: { set: { path: "${ .path + \\"r\\" }" } }
                            - r2: { set: { path: "${ .path + \\"R\\" }" } }
              - join: { set: { path: "${ (map(.left.path // empty) | add) + (map(.right.path // empty) | add) }" } }
              - decide:
                  switch:
                    - again: { when: "${ (.path | length) < 8 }", then: both }
                    - done: { then: end }
            """, "lLrRlLlLrRrR"),
        /** Only the left branch changes the context. The end of the right one must not take the change back. */
        CONTEXT_OF_ONE_BRANCH("""
              - both:
                  fork:
                    branches:
                      - left:
                          do:
                            - l1:
                                set: { mark: l }
                                export: { as: "${ { path: (($context.path // \\"\\") + \\"l\\") } }" }
                            - l2: { set: { mark: L } }
                      - right:
                          do:
                            - r1: { set: { mark: r } }
                            - r2: { set: { mark: R } }
              - decide:
                  switch:
                    - again: { when: "${ ($context.path | length) < 3 }", then: both }
                    - done: { then: finish }
              - finish: { set: { path: "${ $context.path }" } }
            """, "lll"),
        /** Both branches look at the context. The left one must find the items with which its loop began. */
        CONDITIONS_SIDE_BY_SIDE("""
              - start:
                  set: { path: "" }
                  export: { as: "${ { items: [1, 2] } }" }
              - both:
                  fork:
                    branches:
                      - left:
                          if: "${ $context.items != [] }"
                          for: { each: item, in: "${ $context.items }" }
                          do:
                            - one:
                                set: { path: "${ .path + ($item | tostring) }" }
                                export: { as: "${ { items: [] } }" }
                            - two: { set: { path: "${ .path + \\"+\\" }" } }
                      - right:
                          do:
                            - r1: { set: { path: r } }
                            - r2:
                                if: "${ $context.ended != true }"
                                set: { path: "${ .path + \\"R\\" }" }
              - join: { set: { path: "${ (map(.left.path // empty) | add) + (map(.right.path // empty) | add) }" } }
            """, "1+2+rR"),
        BRANCHES_INSIDE_A_BRANCH("""
              - both:
                  fork:
                    branches:
                      - left:
                          do:
                            - inside:
                                fork:
                                  branches:
                                    - one:
                                        if: "${ $context.begun != true }"
                                        do:
                                          - o1:
                                              set: { path: o }
                                              export: { as: "${ { begun: true } }" }
                                          - o2: { set: { path: "${ .path + \\"O\\" }" } }
                                    - two:
                                        if: "${ $context.ended != true }"
                                        do:
                                          - t1: { set: { path: t } }
                                          - t2: { set: { path: "${ .path + \\"T\\" }" } }
                            - merge:
                                set: { path: "${ (map(.one.path // empty) | add) + (map(.two.path // empty) | add) }" }
                      - right:
                          if: "${ $context.ended != true }"
                          do:
                            - r1: { set: { path: r } }
                            - r2: { set: { path: "${ .path + \\"R\\" }" } }
              - join: { set: { path: "${ (map(.left.path // empty) | add) + (map(.right.path // empty) | add) }" } }
            """, "oOtTrR"),
        /** The steps in the catch and in the next attempt continue from the context, as a retried step must. */
        RETRIED("""
              - guarded:
                  try:
                    - a:
                        set: { mark: a }
                        export: { as: "${ { path: ($context.path + \\"a\\") } }" }
                    - b:
                        do:
                          - fail:
                              if: "${ ($context.path | length) < 5 }"
                              raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                          - ok:
                              set: { mark: b }
                              export: { as: "${ { path: ($context.path + \\"b\\") } }" }
                  catch:
                    do:
                      - note:
                          set: { mark: n }
                          export: { as: "${ { path: ($context.path + \\"n\\") } }" }
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - finish: { set: { path: "${ $context.path }" } }
            """, "ananab"),
        /** Without steps in the catch. The failed attempts leave only their context, and that decides about the next one. */
        RETRIED_AFTER_A_STEP("""
              - first:
                  set: { mark: f }
                  export: { as: "${ { path: \\"f\\" } }" }
              - guarded:
                  try:
                    - a:
                        if: "${ $context.path != \\"f\\" }"
                        do:
                          - a1:
                              set: { mark: a }
                              export: { as: "${ { path: ($context.path + \\"a\\") } }" }
                          - a2: { set: { mark: a } }
                    - n:
                        set: { mark: n }
                        export: { as: "${ { path: ($context.path + \\"n\\") } }" }
                    - b:
                        if: "${ ($context.path | length) < 6 }"
                        raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                    - c:
                        set: { mark: c }
                        export: { as: "${ { path: ($context.path + \\"c\\") } }" }
                  catch:
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - finish: { set: { path: "${ $context.path }" } }
            """, "fnananc"),
        /** Only the second attempt prepares something, and that changes the condition for it. */
        RETRIED_WITH_A_CONDITION("""
              - guarded:
                  try:
                    - prepare:
                        if: "${ $context.failed == true }"
                        do:
                          - p1:
                              set: { mark: "${ .mark + \\"p\\" }" }
                              export: { as: "${ { path: $output.mark } }" }
                          - p2: { set: { mark: P } }
                    - call:
                        do:
                          - fail:
                              if: "${ $context.path == null }"
                              raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                          - ok:
                              set: { mark: c }
                              export: { as: "${ { path: ($context.path + \\"c\\") } }" }
                  catch:
                    do:
                      - note:
                          set: { mark: n }
                          export: { as: "${ { path: \\"n\\", failed: true } }" }
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - finish: { set: { path: "${ $context.path }" } }
            """, "npc"),
        /** The first step of the list fails twice, as a question that nobody answers in time does. */
        FIRST_STEP_RETRIED_IN_ROUNDS("""
              - guarded:
                  try:
                    - ask:
                        do:
                          - fail:
                              if: "${ ($context.path | length) % 3 != 2 }"
                              raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                          - answer:
                              set: { mark: a }
                              export: { as: "${ { path: ($context.path + \\"a\\") } }" }
                  catch:
                    do:
                      - remind:
                          set: { mark: r }
                          export: { as: "${ { path: ($context.path + \\"r\\") } }" }
                      - wait: { set: { mark: w } }
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - decide:
                  switch:
                    - again: { when: "${ ($context.path | length) < 6 }", then: guarded }
                    - done: { then: finish }
              - finish: { set: { path: "${ $context.path }" } }
            """, "rrarra"),
        /** The input of each process says which step is broken at that time. */
        BROKEN_FOR_A_TIME("""
              - guarded:
                  try:
                    - call:
                        do:
                          - fail:
                              if: "${ $workflow.input.broken == \\"call\\" }"
                              raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                          - ok:
                              set: { mark: c }
                              export: { as: "${ { path: ($context.path + \\"c\\") } }" }
                    - use:
                        do:
                          - fail:
                              if: "${ $workflow.input.broken == \\"use\\" }"
                              raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                          - ok:
                              set: { mark: u }
                              export: { as: "${ { path: ($context.path + \\"u\\") } }" }
                  catch:
                    do:
                      - remind:
                          set: { mark: r }
                          export: { as: "${ { path: ($context.path + \\"r\\") } }" }
                      - wait: { set: { mark: w } }
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - finish: { set: { path: "${ $context.path }" } }
            """, "cu"),
        /** The inner try gives up after one retry, and the outer one starts everything again. */
        RETRIED_INSIDE_A_RETRY("""
              - outer:
                  try:
                    - first:
                        set: { mark: f }
                        export: { as: "${ { path: ($context.path + \\"f\\") } }" }
                    - inner:
                        try:
                          - work:
                              do:
                                - w:
                                    set: { mark: w }
                                    export: { as: "${ { path: ($context.path + \\"w\\") } }" }
                                - fail:
                                    if: "${ ($context.path | length) < 9 }"
                                    raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                        catch:
                          do:
                            - i:
                                set: { mark: i }
                                export: { as: "${ { path: ($context.path + \\"i\\") } }" }
                          retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 1 } } }
                  catch:
                    do:
                      - o:
                          set: { mark: o }
                          export: { as: "${ { path: ($context.path + \\"o\\") } }" }
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - finish: { set: { path: "${ $context.path }" } }
            """, "fwiwiofwiw"),
        /** The second and third attempt fail before one of their steps has started, so only their catch is recorded. */
        RETRIED_WITHOUT_A_STEP("""
              - guarded:
                  try:
                    - ask:
                        if: "${ $context.path == null }"
                        raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                    - answer:
                        if: "${ if ($context.path | length) < 3 then error(\\"no answer\\") else true end }"
                        set: { mark: a }
                        export: { as: "${ { path: ($context.path + \\"a\\") } }" }
                  catch:
                    do:
                      - remind:
                          set: { mark: r }
                          export: { as: "${ { path: ($context.path + \\"r\\") } }" }
                      - wait: { set: { mark: w } }
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - finish: { set: { path: "${ $context.path }" } }
            """, "rrra"),
        /** Only {@link #aStepThatWasLeftOutStaysLeftOut} runs it. */
        LEFT_OUT("""
              - each:
                  for: { each: item, in: "${ [1, 2] }" }
                  do:
                    - one: { set: { path: "${ .path + \\"1\\" }" } }
                    - two:
                        if: "${ $workflow.input.broken == \\"!\\" }"
                        set: { path: "${ .path + \\"!\\" }" }
                    - three:
                        do:
                          - x: { set: { path: "${ .path + \\"x\\" }" } }
                          - y: { set: { path: "${ .path + \\"y\\" }" } }
                    - four:
                        if: "${ $workflow.input.broken == \\"!\\" }"
                        set: { path: "${ .path + \\"!\\" }" }
            """, "1xy1xy!"),
        /** Both branches change the context, so {@link #aFailureDoesNotTakeBackAChangeInAnotherBranch} sets the order. */
        RETRIED_IN_A_BRANCH("""
              - both:
                  fork:
                    branches:
                      - first:
                          do:
                            - guarded:
                                try:
                                  - call:
                                      do:
                                        - fail:
                                            if: "${ ($context.path | length) < 3 }"
                                            raise: { error: { type: "https://example.com/test", status: 503, title: test } }
                                        - ok:
                                            set: { mark: c }
                                            export: { as: "${ { path: ($context.path + \\"c\\") } }" }
                                catch:
                                  do:
                                    - remind:
                                        set: { mark: r }
                                        export: { as: "${ { path: ($context.path + \\"r\\") } }" }
                                    - wait: { set: { mark: w } }
                                  retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
                      - other:
                          do:
                            - x:
                                set: { mark: x }
                                export: { as: "${ { path: ($context.path + \\"x\\") } }" }
              - finish: { set: { path: "${ $context.path }" } }
            """, "rxrc"),
        /** Two steps for each of three events. Only {@link #stepsForAnEventAreNotContinuedForTheNextOne} sends events. */
        FOR_EACH_EVENT("""
              - both:
                  fork:
                    branches:
                      - gather:
                          listen:
                            to:
                              any: [ { with: { type: test } } ]
                              until: "${ length == 3 }"
                          foreach:
                            item: event
                            do:
                              - one: { set: { mark: "1" } }
                              - two: { set: { mark: "2" } }
                      - other:
                          do:
                            - x:
                                set: { mark: x }
                                export: { as: "${ { path: $output.mark } }" }
              - finish: { set: { path: "${ $context.path }" } }
            """, "x"),
        /** Only the tests about waits run it and the next one, because it needs an event. */
        QUESTION("""
              - ask:
                  try:
                    - question:
                        listen: { to: { one: { with: { type: test } } } }
                  catch:
                    retry: { delay: { milliseconds: 1 }, limit: { attempt: { count: 5 } } }
              - finish: { set: { path: q } }
            """, "q"),
        QUESTION_OF_A_FUNCTION("""
            use:
              functions:
                question:
                  listen: { to: { one: { with: { type: test } } } }
            do:
              - ask: { call: question }
              - finish: { set: { path: q } }
            """, "q");

        final String document;
        final Workflow workflow;
        final String expected;

        Definition(String steps, String expected) {
            document = "document: { dsl: '1.0.3', namespace: test, name: history, version: '1.0.0' }\n"
                    + (steps.contains("\ndo:\n") ? steps : "do:\n" + steps);
            this.expected = expected;
            try {
                workflow = WorkflowReader.readWorkflowFromString(document, WorkflowFormat.YAML);
            } catch (IOException invalid) {
                throw new UncheckedIOException(invalid);
            }
        }
    }

    /** Records steps as the JPA writer does, and stops answering after a number of checkpoints, as a dead process does. */
    private static final class Recorder implements PersistenceInstanceWriter {
        private final List<Step> steps;
        private final int crashAfter;
        private final CompletableFuture<Void> crashed = new CompletableFuture<>();
        private final List<String> started = Collections.synchronizedList(new ArrayList<>());
        /** Answers on another thread, as the JPA writer does. */
        private volatile Function<String, CompletableFuture<Void>> whenStarted = step -> CompletableFuture.runAsync(() -> { });
        private long order;
        private int checkpoints;

        Recorder(List<Step> steps, int crashAfter) {
            this.steps = new ArrayList<>(steps);
            this.crashAfter = crashAfter;
            order = steps.stream().mapToLong(Step::order).max().orElse(0);
        }

        private synchronized CompletableFuture<Void> write(TaskContext task, boolean completed, PersistenceTaskInfo info) {
            var step = new Step(task.position().jsonPointer(), task.iteration(), StepHistory.around(task),
                    StepHistory.exports(task), completed, ++order, () -> info);
            if (checkpoints == crashAfter) {
                crashed.complete(null);
                return new CompletableFuture<>();
            }
            checkpoints++;
            notifyAll();
            Step retry = find(step.position(), step.number());
            if (retry != null && retry.completed()) {
                crashed.completeExceptionally(new AssertionError("recorded twice: " + step));
            }
            steps.remove(retry);
            steps.add(step);
            return done();
        }

        private synchronized Step find(String position, int number) {
            return steps.stream().filter(step -> step.position().equals(position) && step.number() == number)
                    .findAny().orElse(null);
        }

        private synchronized List<Step> recorded() {
            return List.copyOf(steps);
        }

        private synchronized void awaitCheckpoints(int number) throws InterruptedException {
            for (long end = System.nanoTime() + SECONDS.toNanos(10); checkpoints < number; wait(100)) {
                assertTrue(System.nanoTime() < end, () -> "only " + checkpoints + " checkpoints");
            }
        }

        @Override
        public CompletableFuture<Void> taskCompleted(WorkflowContextData workflow, TaskContextData data) {
            var task = (TaskContext) data;
            if (workflow.instanceData() instanceof RestoredWorkflowInstance restored) {
                restored.completed(task);
            }
            var next = (AbstractTaskExecutor<?>) task.transition().next();
            return write(task, true, new CompletedTaskInfo(task.completedAt(), task.output(), workflow.context(),
                    task.transition().isEndNode(), next == null ? null : next.position().jsonPointer(), task.iteration(),
                    Map.copyOf(workflow.instanceData().metadata())));
        }

        @Override
        public CompletableFuture<Void> taskRetried(WorkflowContextData workflow, TaskContextData data) {
            var task = (TaskContext) data;
            if (find(task.position().jsonPointer(), task.iteration()) != null) {
                return taskStarted(workflow, data);
            }
            return write(task, false, new RetriedTaskInfo(task.retryAttempt(), Map.copyOf(workflow.instanceData().metadata())));
        }

        @Override
        public CompletableFuture<Void> taskStarted(WorkflowContextData workflow, TaskContextData task) {
            started.add(task.position().jsonPointer());
            return whenStarted.apply(task.position().jsonPointer());
        }

        private static CompletableFuture<Void> done() {
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletableFuture<Void> started(WorkflowContextData workflow) { return done(); }
        @Override public CompletableFuture<Void> completed(WorkflowContextData workflow) { return done(); }
        @Override public CompletableFuture<Void> failed(WorkflowContextData workflow, Throwable error) { return done(); }
        @Override public CompletableFuture<Void> aborted(WorkflowContextData workflow) { return done(); }
        @Override public CompletableFuture<Void> suspended(WorkflowContextData workflow) { return done(); }
        @Override public CompletableFuture<Void> resumed(WorkflowContextData workflow) { return done(); }
        @Override public void close() { }
    }

    /** An engine as in a process of its own. It has a new workflow, or the one that the process before it left behind. */
    private static final class Process implements AutoCloseable {
        private final CompletableFuture<Integer> listens = new CompletableFuture<>(); // The number of the first one.
        private final InMemoryEvents events = new InMemoryEvents() {
            @Override
            public TypeEventRegistration register(TypeEventRegistrationBuilder type, Consumer<CloudEvent> consumer,
                    WorkflowContext workflow, TaskContext task) {
                var registration = super.register(type, consumer, workflow, task);
                listens.complete(task.iteration());
                return registration;
            }
        };
        private final Recorder recorder;
        private final WorkflowApplication application;
        private final WorkflowInstance workflow;

        /** Starts a new workflow. */
        Process(Definition definition, int crashAfter) {
            this(definition, null, List.of(), crashAfter, "");
        }

        Process(Definition definition, WorkflowStatus status, List<Step> recorded, int crashAfter, String broken) {
            this(definition, status, recorded, Map.of(), crashAfter, broken);
        }

        /**
         * @param status the recorded status of the workflow; none for a new one
         * @param waits  how many runs of each step are over because of their waits
         * @param broken the step that is broken as long as this process runs
         */
        Process(Definition definition, WorkflowStatus status, List<Step> recorded, Map<String, Integer> waits,
                int crashAfter, String broken) {
            recorder = new Recorder(recorded, crashAfter);
            application = WorkflowApplication.builder().withId("history").disableLifeCycleCEPublishing()
                    .disableStatusChangePublishing().withEventConsumer(events).withEventPublisher(events)
                    .withListener(new WorkflowPersistenceListener(recorder)).build();
            var pinned = application.workflowDefinition(definition.workflow);
            var input = application.modelFactory().fromAny(Map.of("path", "", "broken", broken));
            workflow = status == null ? pinned.instance(input) : RestoredWorkflowInstance.of(pinned,
                    new PersistenceWorkflowInfo("crashed", Instant.now(), input, status,
                            new StepHistory(recorded, () -> waits), Map.of()));
            if (workflow instanceof RestoredWorkflowInstance restored) {
                restored.prepare();
            }
        }

        void send() {
            events.publish(CloudEventBuilder.v1().withId(UUID.randomUUID().toString()).withType("test")
                    .withSource(URI.create("test")).build());
        }

        @Override
        public void close() {
            application.close();
        }
    }

    /** Runs with a crash after each of these numbers of checkpoints, one after the other, until the workflow ends. */
    private static Recorder run(Definition definition, int... crashes) throws Exception {
        return run(definition, List.of(), List.of(), crashes);
    }

    /**
     * @param recorded the records of an earlier process; none starts a new workflow
     * @param broken   the broken step of each process; none if the list is shorter
     */
    private static Recorder run(Definition definition, List<Step> recorded, List<String> broken, int... crashes)
            throws Exception {
        List<Step> steps = recorded;
        for (int run = 0; run <= crashes.length; run++) {
            try (var process = new Process(definition, run == 0 && recorded.isEmpty() ? null : RUNNING, steps,
                    run < crashes.length ? crashes[run] : -1, run < broken.size() ? broken.get(run) : "")) {
                var result = process.workflow.start();
                CompletableFuture.anyOf(result, process.recorder.crashed).get(10, SECONDS);
                if (!process.recorder.crashed.isDone()) {
                    assertEquals(definition.expected, path(result));
                    return process.recorder;
                }
                steps = process.recorder.recorded();
            }
        }
        throw new AssertionError("the last run has no crash");
    }

    private static Object path(CompletableFuture<WorkflowModel> result) throws Exception {
        return result.get(10, SECONDS).asMap().orElseThrow().get("path");
    }

    /** What completed. The numbers of steps that failed are not recorded, so a retry can get such a number after a crash. */
    private static List<String> completed(Definition definition, Recorder recorder) {
        return recorder.recorded().stream().filter(Step::completed).map(step -> definition.document.contains("catch:")
                ? step.position() : step.position() + "#" + step.number()).sorted().toList();
    }

    @ParameterizedTest
    @EnumSource(value = Definition.class, mode = EnumSource.Mode.EXCLUDE,
            names = {"LEFT_OUT", "RETRIED_IN_A_BRANCH", "FOR_EACH_EVENT", "QUESTION", "QUESTION_OF_A_FUNCTION"})
    void aCrashAfterAnyCheckpointChangesNothing(Definition definition) throws Exception {
        Recorder undisturbed = run(definition);
        List<String> expected = completed(definition, undisturbed);
        IntStream.range(0, undisturbed.checkpoints).boxed()
                .flatMap(first -> Stream.of(new int[] {first}, new int[] {first, 0}, new int[] {first, 1},
                        new int[] {first, 2}, new int[] {first, 1, 1, 1}))
                .parallel().forEach(crashes -> {
                    String where = definition + " crashed after " + Arrays.toString(crashes) + " checkpoints";
                    try {
                        assertEquals(expected, completed(definition, run(definition, crashes)), where);
                    } catch (Exception failure) {
                        throw new AssertionError(where, failure);
                    }
                });
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void aLaterFailureIsNotTakenForTheOneThatWasHandledBefore(int secondCrash) throws Exception {
        // The first process stops while it handles the failure of "call". After the restart "call" succeeds, "use" fails,
        // and the workflow stops again: before that failure, or while it handles it.
        Recorder recorder = run(Definition.BROKEN_FOR_A_TIME, List.of(), List.of("call", "use", "use"), 1, secondCrash,
                4 - secondCrash);
        String guarded = "do/0/guarded/";
        assertEquals(Stream.of("catch/do/0/remind", "catch/do/0/remind", "catch/do/1/wait", "try", "try/0/call/do",
                        "try/0/call/do/1/ok", "try/1/use/do", "try/1/use/do/1/ok").map(guarded::concat).toList(),
                completed(Definition.BROKEN_FOR_A_TIME, recorder).stream().filter(step -> step.startsWith(guarded)).toList());
    }

    @Test
    void aChangeOfTheContextIsNotKeptWithoutTheStepThatMadeIt() throws Exception {
        // The left branch has changed the context and stops before that step is recorded. The records of the right branch
        // were written after the change, so they hold it.
        var definition = Definition.CONTEXT_OF_ONE_BRANCH;
        Recorder undisturbed = run(definition);
        var changed = undisturbed.find("do/0/both/branch/0/left/do/0/l1", 1);
        List<Step> right = undisturbed.recorded().stream()
                .filter(step -> step.position().contains("/right") && step.number() == 1)
                .map(step -> withContextOf(changed, step)).toList();
        assertEquals(3, right.size());
        assertEquals(completed(definition, undisturbed), completed(definition, run(definition, right, List.of())));
    }

    /** The step as it is recorded when the other one, in a parallel branch, has just changed the context. */
    private static Step withContextOf(Step other, Step step) {
        var info = (CompletedTaskInfo) step.info().get();
        var context = ((CompletedTaskInfo) other.info().get()).context();
        return new Step(step.position(), step.number(), step.around(), step.exports(), true, step.order(),
                () -> new CompletedTaskInfo(info.instant(), info.model(), context, info.isEndNode(), info.nextPosition(),
                        step.number()));
    }

    @Test
    void aStepThatWasLeftOutStaysLeftOut() throws Exception {
        // The first process stops in the second pass, inside of "three". After the restart the conditions are true.
        var definition = Definition.LEFT_OUT;
        Recorder recorder = run(definition, List.of(), List.of("", "!"), 6);
        assertEquals(List.of("do/0/each/do/3/four#1"), completed(definition, recorder).stream()
                .filter(step -> step.matches(".*/(two|four)#.")).toList());
    }

    @Test
    void aFailureDoesNotTakeBackAChangeInAnotherBranch() throws Exception {
        var definition = Definition.RETRIED_IN_A_BRANCH;
        List<Step> steps;
        try (var process = new Process(definition, -1)) {
            var held = new CompletableFuture<Void>();
            process.recorder.whenStarted = step -> step.endsWith("/x") ? held
                    : step.endsWith("/wait") ? new CompletableFuture<>() : CompletableFuture.completedFuture(null);
            process.workflow.start();
            process.recorder.awaitCheckpoints(1); // The first step for the failure.
            held.complete(null);
            process.recorder.awaitCheckpoints(3); // The other branch.
            steps = process.recorder.recorded();
        }
        run(definition, steps, List.of()); // The step fails again. Then its handling goes on after the first step.
    }

    @Test
    void stepsForAnEventAreNotContinuedForTheNextOne() throws Exception {
        var definition = Definition.FOR_EACH_EVENT;
        List<Step> steps;
        try (var process = new Process(definition, 3)) {
            var held = new CompletableFuture<Void>();
            process.recorder.whenStarted = step -> step.endsWith("/x") ? held : CompletableFuture.completedFuture(null);
            process.workflow.start();
            process.listens.get(10, SECONDS);
            process.send();
            process.recorder.awaitCheckpoints(2);
            held.complete(null); // The other branch changes the context after the first step for this event.
            process.recorder.crashed.get(10, SECONDS);
            steps = process.recorder.recorded().stream().filter(step -> step.position().matches(".*/(one|x)")).toList();
        }
        assertEquals(2, steps.size());
        try (var process = new Process(definition, RUNNING, steps, -1, "")) {
            var result = process.workflow.start();
            process.listens.get(10, SECONDS);
            process.recorder.awaitCheckpoints(1); // The other branch ends without waiting for an event.
            for (int event = 1; event <= 3; event++) {
                process.send();
                process.recorder.awaitCheckpoints(1 + 2 * event);
            }
            assertEquals(definition.expected, path(result));
            assertEquals(List.of("one#1", "one#2", "one#3", "one#4", "two#1", "two#2", "two#3"),
                    completed(definition, process.recorder).stream().filter(step -> step.matches(".*/(one|two)#."))
                            .map(step -> step.substring(step.lastIndexOf('/') + 1)).toList());
        }
    }

    /** The number of a run identifies its wait, and a run whose wait timed out has no record. */
    @ParameterizedTest
    @CsvSource({"QUESTION,do/0/ask/try/0/question,0,1", "QUESTION,do/0/ask/try/0/question,3,4",
            "QUESTION_OF_A_FUNCTION,do/0/ask,1,2", "QUESTION_OF_A_FUNCTION,do/0/ask,4,5"}) // The call has the number before.
    void aStepThatWaitsIsCountedByItsWaits(Definition definition, String step, int over, int number) throws Exception {
        try (var process = new Process(definition, RUNNING, List.of(), Map.of(step, over), -1, "")) {
            var result = process.workflow.start();
            assertEquals(number, process.listens.get(10, SECONDS));
            process.send();
            assertEquals(definition.expected, path(result));
            assertTrue(completed(definition, process.recorder).contains(
                    definition == Definition.QUESTION ? step : step + "#" + number));
        }
    }

    @Test
    void aRetryWhoseWaitIsOverWaitsAnewAndOnlyOnce() throws Exception {
        String question = "do/0/ask/try/0/question";
        List<Step> steps = List.of(new Step(question, 2, List.of(new Scope("do/0/ask/try", 1, "try", 1)), false, false, 1,
                () -> new RetriedTaskInfo(1, Map.of())));
        for (int over : new int[] {1, 2, 2}) { // The second wait can still be answered, then no more, but the third one.
            try (var process = new Process(Definition.QUESTION, RUNNING, steps, Map.of(question, over), -1, "")) {
                process.workflow.start();
                assertEquals(over + 1, process.listens.get(10, SECONDS));
                steps = process.recorder.recorded();
                assertEquals(over, steps.size());
            }
        }
        try (var process = new Process(Definition.QUESTION, RUNNING, steps, Map.of(question, 2), 1, "")) {
            process.workflow.start();
            assertEquals(3, process.listens.get(10, SECONDS));
            process.send();
            process.recorder.crashed.get(10, SECONDS);
            steps = process.recorder.recorded();
        }
        assertEquals(List.of("2 started", "3 completed"), steps.stream().map(step -> step.number()
                + (step.completed() ? " completed" : " started")).toList());
        run(Definition.QUESTION, steps, List.of()); // It ends without an event.
    }

    @Test
    void theWorkflowKeepsItsMetadata() throws Exception {
        List<Step> steps;
        try (var process = new Process(Definition.STRAIGHT, 2)) {
            process.workflow.addMetadataIfAbsent("asked", () -> "anna");
            process.workflow.start();
            process.recorder.crashed.get(10, SECONDS);
            steps = process.recorder.recorded();
        }
        try (var process = new Process(Definition.STRAIGHT, RUNNING, steps, -1, "")) {
            assertEquals(Map.of("asked", "anna"), process.workflow.metadata());
            process.workflow.removeMetadata("asked");
            process.workflow.addMetadataIfAbsent("answered", () -> "ben");
            process.workflow.start().get(10, SECONDS);
            assertEquals(Map.of("answered", "ben"),
                    process.recorder.find("do/2/c", 1).info().get().additionalObjects());
        }
    }

    /** The first step in each branch has completed. The second one was running. */
    private static List<Step> stoppedInBothBranches() throws Exception {
        return run(Definition.CONDITIONS_SIDE_BY_SIDE).recorded().stream()
                .filter(step -> step.number() == 1 && step.position().matches(".*/(start|one|r1)")).toList();
    }

    @Test
    void parallelBranchesComeToTheirPlacesOneAfterAnother() throws Exception {
        try (var process = new Process(Definition.CONDITIONS_SIDE_BY_SIDE, RUNNING, stoppedInBothBranches(), -1, "")) {
            var first = new CompletableFuture<Void>();
            var held = new CompletableFuture<Void>();
            process.recorder.whenStarted = step -> step.matches(".*/(left|right)/do") && first.complete(null) ? held
                    : CompletableFuture.completedFuture(null);
            var result = process.workflow.start();
            first.get(10, SECONDS);
            assertThrows(TimeoutException.class, () -> result.get(100, MILLISECONDS));
            assertEquals(1, process.recorder.started.stream().filter(step -> step.matches(".*/(left|right)/do")).count());
            held.complete(null);
            assertEquals(Definition.CONDITIONS_SIDE_BY_SIDE.expected, path(result));
        }
    }

    @Test
    void aBranchDoesNotSeeOnItsWayWhatAnotherOneChanged() throws Exception {
        List<Step> steps = stoppedInBothBranches();
        var changed = steps.stream().filter(step -> step.position().endsWith("/one")).findAny().orElseThrow();
        steps = steps.stream().map(step -> step.position().endsWith("/r1") ? withContextOf(changed, step) : step).toList();
        for (int i = 0; i < 20; i++) { // Each branch is sometimes the first one to come to its place.
            run(Definition.CONDITIONS_SIDE_BY_SIDE, steps, List.of());
        }
    }

    @Test
    void aSuspendedWorkflowWaitsAtThePlaceWhereItWas() throws Exception {
        try (var process = new Process(Definition.CONDITIONS_SIDE_BY_SIDE, SUSPENDED, stoppedInBothBranches(), -1, "")) {
            var result = process.workflow.start();
            assertThrows(TimeoutException.class, () -> result.get(100, MILLISECONDS));
            assertEquals(List.of(), process.recorder.started);
            process.workflow.resume();
            assertEquals(Definition.CONDITIONS_SIDE_BY_SIDE.expected, path(result));
        }
    }

    @Test
    void aWorkflowCanBeCancelledBeforeAllBranchesAreAtTheirPlace() throws Exception {
        try (var process = new Process(Definition.CONDITIONS_SIDE_BY_SIDE, RUNNING, stoppedInBothBranches(), -1, "")) {
            var branches = new Semaphore(0);
            var held = new CompletableFuture<Void>();
            process.recorder.whenStarted = step -> {
                if (step.matches(".*/(left|right)/do")) {
                    branches.release();
                }
                return branches.availablePermits() < 2 ? CompletableFuture.completedFuture(null) : held;
            };
            var result = process.workflow.start();
            assertTrue(branches.tryAcquire(2, 10, SECONDS)); // One is at its place. The other one is on its way.
            process.workflow.cancel();
            held.complete(null);
            assertInstanceOf(CancellationException.class,
                    result.handle((value, failure) -> failure.getCause()).get(10, SECONDS));
            assertEquals(Optional.empty(), process.application.workflowDefinition(Definition.CONDITIONS_SIDE_BY_SIDE.workflow)
                    .activeInstance(process.workflow.id()));
            assertEquals(List.of(), process.recorder.started.stream().filter(step -> step.matches(".*/(two|r2)")).toList());
        }
    }

    @Test
    void anInstanceThatAsksByPositionAloneFailsInsteadOfRunningStepsAgain() {
        var history = new StepHistory(List.of(new Step("do/0/ask", 1, List.of(), false, true, 1,
                () -> new CompletedTaskInfo(Instant.now(), null, null, false, null, 1))), Map::of);
        assertFalse(history.isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> history.remove("do/0/ask"));
    }
}
