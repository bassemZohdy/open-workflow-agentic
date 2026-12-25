# WP-109 handoff: the steps of a group do not start after its time limit

Status: implemented and author-checked. No independent review. WP-109 stays partial. The behaviour is described in
[lifecycle, 9.16](../../lifecycle.md). The area belongs to GPT in the execution plan; the work crossed areas under the delivery agreement.

## Why

An experiment with the pinned engine (SDK 7.35.3) showed that a time limit only ends the waiting for a group of steps. If a `catch` lets
the workflow go on, the steps of the group that have not begun yet still run, one after another. The same holds for an attempt of a `try`
that is given up because of its time limit: its steps then run beside those of the next attempt. So a payment could be made after the
workflow had taken the way of the timeout, or twice.

## Changed

- `TimeLimitGuard` is a listener of the engine with the highest priority. It notes when each group with a time limit starts, and does not
  answer for a step whose group is out of time. The engine then never runs the step.
- `GovernedTaskGuard` (WP-102) now also checks the authority when a step is retried. The engine reports such a step with an event of its
  own, which the guard did not handle. The guard is off by default.

## For whoever upgrades the engine

- The guard tells the attempts of a `try` apart by the object that the engine hands from step to step within an attempt. Nothing else
  separates two attempts that run at the same time. `TimeLimitGuardTest.noStepOfAnAttemptCountsAfterItsTime` fails if a new version
  changes this.
- If the engine one day stops the steps of a group by itself, the guard can go. `TimeLimitGuardTest` then still has to pass without it.

## Tests

| Case | Test |
|---|---|
| Each kind of group and of time limit: `do`, `for`, `fork`, `try`; by value, by name and by expression; groups inside groups | `TimeLimitGuardTest` |
| Two attempts at the same time; a loop that runs the same group again; steps of the `catch` | `TimeLimitGuardTest` |
| Without a limit, and within the time, nothing is held | `TimeLimitGuardTest` |
| The guard, which lives as long as the application, keeps no workflow in memory | `TimeLimitGuardTest` |
| The whole application: the guard comes first, and the late step has no effect | `GroupTimeLimitTest` |
| A grant that is revoked between two attempts | `GovernedTaskGuardTest` |

24 versions of the two guards with one deliberate mistake each were tested. 22 made a test fail at once. The other two broke only for a
limit of centuries, and were noticed after a case for it was added.

## Not done

- A step that has already begun is not stopped, as in the engine. Its late result does not count: see
  [the handoff about late steps](WP-109-late-steps.md).
- The time limit of a whole workflow (`timeout` at the top of a definition) has no effect. The engine does not enforce it: a workflow
  with a limit of 200 ms ran for 700 ms and completed. The documentation called this limit "a second guard"; that is corrected.
- A sub-workflow (`run: workflow`) goes on after a time limit or a cancellation of its parent. This was tried with the engine alone. The
  registry does not know such workflows; see [lifecycle, 9.9, item 9](../../lifecycle.md).
