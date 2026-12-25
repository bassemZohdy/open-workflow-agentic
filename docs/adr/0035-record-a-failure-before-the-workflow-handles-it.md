# ADR-0035: Record a failure before the workflow handles it

**Status:** Proposed; implemented

**Date:** 2026-12-25

**Owners:** WP-109 (timers, deadlines and failover); extends [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md)

## Context and observed evidence

The engine records only steps that completed. A failure that a `try` handles exists in memory only. If the process stopped in the `catch`, the restart had these effects. Tests showed the first two; the third follows from the code of the engine:

1. **The failed step ran again.** If it succeeded this time, the workflow went on as if nothing had failed, although a part of the handling had been done: a person had been asked, or a payment had been taken back.
2. **A step that ended too late could count.** A time limit can end while the step is being recorded. The record stayed, and nothing showed that the workflow had gone the other way.
3. **A delay was lost.** An attempt began at once after a restart, and the failed one was not counted.

## Decision

1. **A failure is recorded before its handling begins**, in the same way as a completed step: with the attempt, the error and the place in the workflow (`task.handled_failure`). The first step of the `catch` waits for it.
2. **The time of the next attempt is recorded before the delay.** After a restart only the rest of the delay is left.
3. **After a restart the decision stands.** The step is not tried again, and `errors`, `when` and `exceptWhen` are not asked again. The workflow goes on in the `catch`, in the delay or in the next attempt.
4. **What is recorded first counts.** Once the failure of an attempt is recorded, the database refuses the records of the steps inside this attempt.
5. **The runtime runs `try` itself** (`RecordedTryExecutor`, adapted from the SDK's executor). The engine offers no event between a failure and its handling.

## Consequences

- Each handled failure costs one more checkpoint, and one more for each repeated attempt. A step inside a `try` costs one more query when it is recorded. If a failure cannot be recorded, the commit gate stops the process like after any other failed checkpoint.
- A crash between the failure and its record still repeats the failed step. Nothing of the handling has happened then.
- The error is stored with its details until the workflow ends. The details can hold what a service answered, like the recorded output of a step.
- An error without `catch.as` is now called `error`, as the DSL defines it. The SDK gave it no name.
- With a new SDK version, the adapted executor has to be compared with the SDK's own one.
- Workflows of an earlier version have no such records. They are restored as before.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Record the failure when the first step of the `catch` starts | No record if there is no such step, and the error is not known there |
| Let the first tried step fail again after the restart | Works with the SDK's executor, but the filters are asked again, with a context that has changed |
| Forbid steps with effects in a `catch` | They are what a `catch` is for |
