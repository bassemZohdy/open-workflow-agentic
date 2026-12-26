# WP-109 handoff: a step that ends after its time limit changes nothing

Status: implemented and author-checked. No independent review. WP-109 stays partial. The behaviour is described in
[lifecycle, 9.16](../../lifecycle.md). The area belongs to GPT in the execution plan; the work crossed areas under the delivery agreement.
The [handoff about groups](WP-109-group-time-limits.md) has the part about steps that have not begun.

## Why

A full build failed because of three faults that had nothing to do with its changes. All three also happen in production.

1. **A late answer stopped the process.** A service answered after the time limit of the step, and the workflow had failed by then. The
   engine still recorded the step. The database refused the record, because those of the workflow were gone, and the commit gate stopped
   all workflows of the process until a restart.
2. **A late answer changed the way of a workflow.** If the workflow still ran, for example in the `catch`, the step was recorded as
   completed. After a restart the workflow went on behind that step. The steps of the `catch` that had already run were forgotten.
3. **Work in the timer thread.** After a time limit and after the delay of a retry the engine goes on in the only timer thread of the JVM.
   While it stored a checkpoint there, no other time limit of the process could end.

The build also showed the shared circuit breaker of the HTTP client ([lifecycle, 9.8](../../lifecycle.md)), which is a change of its own (WP-110).

## Changed

- `TimeLimitGuard` now also judges steps that end. If the time of the step or of a group around it is over, it does not answer, so the
  step is not recorded and no other listener hears of it. Calls also pass a wrapper of the guard, which drops the answer before `export`
  can change the context.
- `CancellationAwareJpaOperations` and `CheckpointingWriter` refuse the record of a step whose workflow has ended (`LateStepException`).
  This is for the short time in which the limit ends while the checkpoint waits. The gate then holds this step only.
- `TimerThreadGuard` lets a workflow leave the timer thread at the first event after it. When the engine is built it also gives that
  thread the class loader of the application. A full build had shown why: the thread still had the class loader of an earlier test
  application, the first HTTP call after a time limit loaded a part of the fault tolerance library with it, and from then on every call
  of the process failed. In a deployment this needs a first time limit from a thread with a wrong class loader, which nobody has seen.

## For whoever upgrades the engine

- The guard judges by its own clock, which starts before the timer of the engine. So a step that the guard lets through can still be too
  late for the engine, but a step that the guard holds is always ended by the engine's timer. Keep this order.
- Hold a step only if a timer of the engine is sure to end it, or its workflow hangs. The timers for the limits of a `retry` stop when the
  last step inside the `try` has ended, so these limits do not count for the end of the `try` itself. The first version of the guard
  got this wrong; `TimeLimitGuardTest.aTryIsNotHeldIfTheTimeOfItsAttemptsEndsAfterItsLastStep` shows the case.
- `TimerThreadGuard` knows the thread by its name (`CompletableFutureDelayScheduler`). If a new Java version changes the name,
  `TimerThreadGuardTest` fails.
- In `export.as`, `.` is the present context for the engine, not the output of the step. The definitions of this project name `$output`
  and `$context` and do not depend on it.

## Tests

| Case | Test |
|---|---|
| A step that ends after its own time, that of its group, or that of its attempt | `TimeLimitGuardTest` |
| A service that answers after the workflow has failed or completed: the process stays healthy, others go on | `LateAnswerTest` |
| A service that answers while the workflow goes on without it: no record, and the context stays | `LateAnswerTest` |
| A crash after that: the workflow goes on in the `catch` | `RepeatedStepsRestoreTest` |
| The limit ends while the record of a step or of a retry waits for the database, and the workflow fails | `LateCancelledCheckpointTest` |
| Only the steps of an ended workflow are excused, never the record of its end | `CheckpointingWriterTest` |
| While a listener works after a time limit or a retry delay, other time limits end | `TimerThreadGuardTest` |

29 versions of these classes with one deliberate mistake each were tested. All made a test fail, one of them (a `TimerThreadGuard` that
does not act before a step starts) only after a test case had been changed.

## Not done

- **A handled failure is not recorded.** If the process stops while a workflow handles a failure or a time limit, the step runs again
  after the restart, or, if the limit ended while the step was being recorded, the workflow goes on behind it. See 9.13 and 9.16.
- `export` of a late step that is not a call still changes the context of a workflow that goes on.
- A call that has begun is not stopped. Only the log tells that its result did not count.
