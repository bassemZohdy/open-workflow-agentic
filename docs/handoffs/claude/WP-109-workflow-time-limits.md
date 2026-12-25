# WP-109 handoff: the time limit of a whole workflow

Status: implemented and author-checked. No independent review. WP-109 stays partial. The behaviour is described in
[lifecycle, 9.17](../../lifecycle.md). The area belongs to GPT in the execution plan; the work crossed areas under the delivery agreement.

## Why

An experiment with the pinned engine (SDK 7.35.3) showed that it ignores the `timeout` at the top of a definition, whether it is written
there or named: a workflow with a limit of 200 ms ran for 700 ms and completed. The time limits of steps are enforced. The platform did not
read this limit either, and the documentation called it "a second guard".

## Changed

- `WorkflowTimeLimit` reads the limit from the definition. `WorkflowEngine.timeLimit` gives it to the lifecycle service.
- `InstanceService` pins the shorter one of this limit and `agentic.reconciler.max-lifetime`, with the mechanism that the maximum lifetime
  had already: one immutable row per instance (`task.instance_lifetime`), enforced by the reconciler. No migration.
- `DefinitionCheck` refuses a limit that cannot be used, so the application does not start with it.

## For whoever upgrades the engine

If the engine enforces the limit one day, a workflow ends as faulted in the engine and as `FAILED` in the registry, unless the reconciler was
faster. Then decide which of the two should do it. The deadline in the registry also holds while the application is down.

7 faults were put into copies of the code, one in each. The tests notice 6 of them. For the last one, a check before the start that is
always on, a test was added to `InstanceLifetimePinTest`.

## Not done

- A limit that is calculated from the input.
- An end right at the deadline. It comes with the next pass of the reconciler, by default within 30 seconds.
- Sub-workflows ([lifecycle, 9.9, item 9](../../lifecycle.md)), and several replicas (the owner lease of WP-109).
