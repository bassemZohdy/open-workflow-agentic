# WP-109 handoff: a handled failure stays handled after a restart

Status: implemented and author-checked. No independent review. WP-109 stays partial. The behaviour is described in
[lifecycle, 9.13](../../lifecycle.md), the decisions in [ADR 0035](../../adr/0035-record-a-failure-before-the-workflow-handles-it.md).
The area belongs to GPT in the execution plan; the work crossed areas under the delivery agreement.

## Why

The engine records only steps that completed. If the process stopped while a workflow handled a failure in a `catch`, the failed step ran
again after the restart. If it succeeded this time, the workflow went on as if nothing had failed, although a part of the handling had
been done. A retry also lost its delay.

## Changed

- `RecordedTryExecutor` runs each `try`. It is adapted from the SDK's `TryExecutor`. `RecordedTries` registers it and leaves all other
  steps to the engine's own executors, also to those of Quarkus Flow.
- `FailureRecords.failureHandled` is a new checkpoint (`FAILURE_HANDLED`). It passes the commit gate like the others.
- `task.handled_failure` (V77.19) holds the records. They share the sequence of `task.step_place`, so the order of steps and failures is
  known. They are removed with the other records of the workflow.
- `StepHistory` replays failures together with the steps. `RestoredWorkflowInstance.handledFailure` tells the executor where to go on.
- `CancellationAwareJpaOperations.lockForStep` refuses the record of a step whose attempt has already failed. The step is held, and the
  process stays healthy.

A second fault was found on the way: if the process stopped during a repeated attempt and that attempt failed too, its `catch` began with
the input of the `try` instead of the output of the `catch` before. Earlier versions have it too.

## For whoever upgrades the engine

- Compare `RecordedTryExecutor` with the SDK's `TryExecutor`. Its Javadoc lists the intended differences.
- `TaskContext` takes the number of the attempt from its parent (`tryRetryCount`). The records depend on it.
- `RecordedTries` finds the engine's executor factory with the service loader. If Quarkus Flow registers its factory in another way, the
  steps `for`, `switch` and `listen` lose their Quarkus Flow executors.

## Checked

| Test | What it shows |
|---|---|
| `StepHistoryTest` | A crash after each checkpoint, also a second one, in memory: the failed step does not run again, attempts count, only the rest of the delay is left, parallel branches do not wait for the delay, and records of earlier versions still work |
| `RepeatedStepsRestoreTest` | The same against PostgreSQL; the error is the same after a restart, also with a NUL character; a step that is recorded after its attempt has failed is refused; the records are removed at the end |
| `CheckpointingWriterTest` | The new checkpoint waits for its commit like the others |
| The tests of human tasks, events, time limits and failing services | A `try` works as before in the whole application |

26 faults were put into copies of the code, one in each. The tests notice 24 of them. For the two others, a next attempt whose time is not
stored and an error text with half a character, `RepeatedStepsRestoreTest` was extended.

## Not done

- A crash between the failure and its record repeats the failed step. Nothing of the handling has happened then.
- Time limits start again after a restart, as before.
- The error is kept with its details until the workflow ends. There is no rule that shortens or hides them.
