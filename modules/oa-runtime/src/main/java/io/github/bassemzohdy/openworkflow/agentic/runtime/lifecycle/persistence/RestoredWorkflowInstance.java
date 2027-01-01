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

import io.serverlessworkflow.api.types.ListenTask;
import io.serverlessworkflow.api.types.TryTask;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowInstance;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowMutableInstance;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.executors.TransitionInfo;
import io.serverlessworkflow.impl.persistence.CompletedTaskInfo;
import io.serverlessworkflow.impl.persistence.PersistenceTaskInfo;
import io.serverlessworkflow.impl.persistence.PersistenceWorkflowInfo;
import io.serverlessworkflow.impl.persistence.RetriedTaskInfo;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * A workflow that goes on after a restart. Adapted from the pinned SDK's WorkflowPersistenceInstance (Apache-2.0), which
 * cannot restore a workflow that passed a position more than once. {@link StepHistory} decides where the workflow goes
 * on. Records without the lists around their steps, written by an earlier version, are used as the SDK does it.
 */
public class RestoredWorkflowInstance extends WorkflowMutableInstance {
  private final PersistenceWorkflowInfo info;
  private final Set<String> userMetaKeys = new HashSet<>();

  static WorkflowInstance of(WorkflowDefinition definition, PersistenceWorkflowInfo info) {
    synchronized (definition) {
      return HeldWorkflows.find(definition, info.id()).orElseGet(() -> {
        var restored = new RestoredWorkflowInstance(definition, info);
        HeldWorkflows.hold(definition, restored);
        return restored;
      });
    }
  }

  /**
   * Ends a workflow that was not started in this process, so that none of its steps runs. The engine refuses to cancel it: it
   * cancels only what was started. This end is reported and recorded like any other cancellation, and afterwards nobody can
   * start the workflow.
   *
   * @param id the engine's id of a workflow that is held back, or that the engine does not hold: it could not be restored
   */
  public static void end(WorkflowDefinition definition, String id) {
    RestoredWorkflowInstance instance;
    synchronized (definition) {
      instance = HeldWorkflows.find(definition, id)
          .filter(RestoredWorkflowInstance.class::isInstance)
          .map(RestoredWorkflowInstance.class::cast)
          // It takes the place of a workflow that was prepared for its first start.
          .orElseGet(() -> new RestoredWorkflowInstance(definition, new PersistenceWorkflowInfo(id, Instant.now(),
              definition.application().modelFactory().fromNull(), null, Map.of(), Map.of())));
    }
    instance.end();
    HeldWorkflows.release(definition, id);
  }

  private void end() {
    startExecution(
        () -> {
          // The engine cancels a suspended workflow, and this one is held back too. Setting the status sends no event.
          setStatus(WorkflowStatus.SUSPENDED);
          cancel();
          return CompletableFuture.failedFuture(new CancellationException("cancelled before it went on"));
        });
  }

  protected RestoredWorkflowInstance(WorkflowDefinition definition, PersistenceWorkflowInfo info) {
    super(definition, info.id(), info.input());
    this.info = info;
    info.tasks()
        .forEach(
            (k, v) -> {
              if (v instanceof CompletedTaskInfo task) {
                iterationsMap.put(k, task.iteration());
              }
            });
    this.startedAt = info.startedAt();
    additionalObjects.putAll(info.tasks() instanceof StepHistory history
        ? history.metadata().orElse(info.metadata()) : info.metadata());
  }

  /**
   * Reads what could change while the workflow was held back. To be called before {@link #start}. If it fails, it can be
   * called again, but a start that failed is not repeated.
   */
  public final void prepare() {
    if (info.tasks() instanceof StepHistory history) {
      history.prepare();
    }
  }

  @Override
  public CompletableFuture<WorkflowModel> start() {
    return startRestoredExecution();
  }

  protected final CompletableFuture<WorkflowModel> startRestoredExecution() {
    return startExecution(
        () -> {
          if (info.status() == WorkflowStatus.SUSPENDED) {
            setSuspended();
            setStatus(WorkflowStatus.SUSPENDED);
          } else {
            setStatus(WorkflowStatus.RUNNING);
          }
          return CompletableFuture.completedFuture(null);
        });
  }

  /** Called before a step that completed after the restore is recorded. */
  final void completed(TaskContext step) {
    if (info.tasks() instanceof StepHistory history) {
      history.completed(step);
    }
  }

  /** The failure with which a {@code try} goes on, if the workflow handled one when it stopped. */
  final Optional<StepHistory.Resumption> handledFailure(WorkflowContext workflow, TaskContext attempted) {
    return info.tasks() instanceof StepHistory history
        ? history.handledFailure(workflow, attempted) : Optional.empty();
  }

  /** When the time of this run of the step is over, if it began before the restart. */
  final Optional<Instant> timeLimit(TaskContext step, TimeLimits.Kind kind) {
    return info.tasks() instanceof StepHistory history ? history.timeLimit(step, kind) : Optional.empty();
  }

  /** Whether a step has nothing left to do when its time is over. The answer to an earlier wait still has to reach it. */
  final boolean onlyWaits(TaskContext step) {
    return step.task() instanceof ListenTask
        && !(info.tasks() instanceof StepHistory history && history.goesOnWithItsWait(step));
  }

  /** Completes when all parallel branches have come to the place where they were. */
  final CompletableFuture<Void> goOn(WorkflowContext workflow, TaskContext step) {
    return info.tasks() instanceof StepHistory history
        ? history.goOn(workflow, step) : CompletableFuture.completedFuture(null);
  }

  @Override
  public void restoreContext(WorkflowContext workflow, TaskContext context) {
    if (info.tasks() instanceof StepHistory history) {
      history.restore(workflow, context, iterationsMap);
      return;
    }
    if (info.tasks().isEmpty()) {
      return;
    }
    PersistenceTaskInfo taskInfo = info.tasks().remove(context.position().jsonPointer());
    if (taskInfo == null) {
      return;
    }
    if (taskInfo instanceof CompletedTaskInfo completedTaskInfo) {
      context.output(completedTaskInfo.model());
      context.completedAt(completedTaskInfo.instant());
      context.transition(
          new TransitionInfo(
              completedTaskInfo.nextPosition() == null
                  ? null
                  : workflow.definition().taskExecutor(completedTaskInfo.nextPosition()),
              completedTaskInfo.isEndNode()));
      workflow.context(completedTaskInfo.context());
    } else if (taskInfo instanceof RetriedTaskInfo retriedTaskInfo) {
      if (context.retryAttempt() == 0) {
        context.retryAttempt(retriedTaskInfo.retryAttempt());
      }
      Optional<TaskContext> searchContext = context.parent();
      while (searchContext.isPresent()) {
        TaskContext tryContext = searchContext.orElseThrow();
        if (tryContext.task() instanceof TryTask) {
          if (tryContext.tryRetryCount().isEmpty()) {
            tryContext.tryRetryCount(retriedTaskInfo.retryAttempt());
          }
          break;
        }
        searchContext = tryContext.parent();
      }
    }
    restoreMetadata(taskInfo.additionalObjects());
  }

  private void restoreMetadata(Map<String, Object> metadata) {
    Set<String> retainKeys;
    synchronized (userMetaKeys) {
      retainKeys = new HashSet<>(userMetaKeys);
      metadata
          .forEach(
              (k, v) -> {
                if (!retainKeys.contains(k)) {
                  additionalObjects.put(k, v);
                  retainKeys.add(k);
                }
              });
      additionalObjects.keySet().retainAll(retainKeys);
    }
  }

  /** Called before the engine runs a step. */
  @Override
  public CompletableFuture<TaskContext> suspendedCheck(TaskContext step) {
    return info.tasks() instanceof StepHistory history && !history.isOnTheWay(step)
        ? cancelCheck(step).thenCompose(super::suspendedCheck)
        : super.suspendedCheck(step);
  }

  /** Called after the engine ran a step, before it ends the step. */
  @Override
  public <T> CompletableFuture<T> cancelCheck(T value) {
    // The engine also checks other values than steps, such as the end of the workflow. Only steps wait for their turn.
    if (!(value instanceof TaskContext step) || !(info.tasks() instanceof StepHistory history)) {
      return super.cancelCheck(value);
    }
    CompletableFuture<Void> arrived = history.goOn(workflowContext, step);
    return arrived.isDone()
        ? super.cancelCheck(value)
        : arrived.thenComposeAsync(
            __ -> super.cancelCheck(value),
            workflowContext.definition().application().executorService());
  }

  @Override
  public <T> T addMetadataIfAbsent(String key, Supplier<T> supplier) {
    synchronized (userMetaKeys) {
      userMetaKeys.add(key);
      return super.addMetadataIfAbsent(key, supplier);
    }
  }

  @Override
  public void removeMetadata(String key) {
    synchronized (userMetaKeys) {
      userMetaKeys.add(key);
      super.removeMetadata(key);
    }
  }

  @Override
  public <T> Optional<T> removeMetadata(String key, Class<T> clazz) {
    synchronized (userMetaKeys) {
      userMetaKeys.add(key);
      return super.removeMetadata(key, clazz);
    }
  }
}
